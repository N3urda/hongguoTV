#include "mediacontroller.h"
#include <QAudioOutput>
#include <QAudioBufferOutput>
#include <QAudioFormat>
#include <QVideoSink>
#include <QVideoFrame>
#include <QElapsedTimer>
#include <QMutex>
#include <QMutexLocker>
#include <atomic>
#include <cmath>
#include <algorithm>
#ifdef HONGGUO_ENABLE_PROBE
#include <QQuickItem>
#include <QQuickWindow>
#include <QRunnable>
#endif

struct MediaConfig {
 quint64 version=0,sourceRevision=0,stopRevision=0,seekRevision=0,seekSourceRevision=0;
 QUrl source;
 bool muted=true,tap=false;
 QMediaPlayer::PlaybackState transport=QMediaPlayer::PausedState;
 qreal rate=1;
 qint64 seek=0;
 int tapEpoch=0;
};
struct MediaShared {
 QMutex mutex;
 MediaConfig desired;
 bool workPosted=false,framePosted=false;
 QVideoFrame frame;
 quint64 frameRevision=0;
 std::atomic_bool alive{true};
 std::atomic<quint64> sourceRevision{0},nativeRevision{0},loads{0},frames{0},gpuFrames{0},dropped{0};
 std::atomic<int> audioPending{0},tapEpoch{0};
 std::atomic_bool overflowPosted{false};
 std::atomic_bool tapActive{false},processedAudio{false},actualMuted{true};
 std::atomic<int> audioOverflows{0};
 std::atomic<double> sourceMs{0};
 std::atomic_bool observeFrame{false};
 std::atomic<int> interopBefore{-1},interopAfter{-1};
#ifdef HONGGUO_ENABLE_PROBE
 MediaShared() { diagnosticClock.start(); }
 QElapsedTimer diagnosticClock;
 QVariantList events;
 std::atomic<quint64> firstFrameRevision{0},sourceProduced{0},sourceDelivered{0},statisticsReads{0};
#endif
};
#ifdef HONGGUO_ENABLE_PROBE
// Bounded numeric milestones only: never retain stream URLs or credentials.
static void mediaEvent(const std::shared_ptr<MediaShared> &s,const char *stage,quint64 revision,QVariantMap fields={}) {
 fields.insert("stage",QString::fromLatin1(stage));
 fields.insert("revision",qulonglong(revision));
 fields.insert("desired_revision",qulonglong(s->sourceRevision.load()));
 fields.insert("at_ms",s->diagnosticClock.nsecsElapsed()/1e6);
 QMutexLocker lock(&s->mutex);
 s->events.append(fields);
 if(s->events.size()>96)s->events.removeFirst();
}
#endif
struct MediaSnapshot {
 quint64 revision=0;
 qint64 position=0,duration=0;
 bool seekable=false;
 QMediaPlayer::PlaybackState state=QMediaPlayer::StoppedState;
 QMediaPlayer::MediaStatus status=QMediaPlayer::NoMedia;
 QMediaPlayer::Error error=QMediaPlayer::NoError;
 QString message;
};

class MediaWorker final : public QObject {
public:
 MediaWorker(std::shared_ptr<MediaShared> shared,MediaController *gui):s(std::move(shared)),gui(gui) {}
 void process() {
  for(;;) {
   MediaConfig config;
   {QMutexLocker lock(&s->mutex);config=s->desired;}
   ensurePlayer();
   const bool sourceChanged=config.sourceRevision!=revision;
   if(sourceChanged) {
    s->nativeRevision=0;
    if(audioLive)audioLive->store(false);
    QObject::disconnect(frameConnection);
    QObject::disconnect(subtitleConnection);
    changing=true;
    QElapsedTimer timer;timer.start();
#ifdef HONGGUO_ENABLE_PROBE
    s->sourceProduced=0;s->sourceDelivered=0;diagnosticSourceRevision=config.sourceRevision;
    mediaEvent(s,"source-begin",config.sourceRevision);
#endif
    // setSource already stops, including same-URL replay. It may wait for
    // FFmpeg teardown; this entire call belongs to the media owner thread.
    if(revision && !config.source.isEmpty() && player->source()==config.source)
     player->setSource(QUrl{}); // Same-URL retry must retire its old renderer too.
    player->setSource(config.source);
    s->sourceMs=timer.nsecsElapsed()/1e6;s->loads++;
    revision=config.sourceRevision;changing=false;
    s->nativeRevision=revision;
#ifdef HONGGUO_ENABLE_PROBE
    mediaEvent(s,"source-end",revision,{{"duration_ms",s->sourceMs.load()}});
#endif
    const auto token=revision;
    frameConnection=connect(frames,&QVideoSink::videoFrameChanged,this,[this,token](const QVideoFrame &frame){forwardFrame(frame,token);},Qt::DirectConnection);
    subtitleConnection=connect(frames,&QVideoSink::subtitleTextChanged,this,[this,token](const QString &text){
     if(token!=s->sourceRevision || !s->alive)return;
     QMetaObject::invokeMethod(gui,[gui=gui,text,token]{gui->applySubtitle(text,token);},Qt::QueuedConnection);
    });
    appliedStop=config.stopRevision;
    // A seek from an earlier media must never be applied to the new stream.
    appliedSeek=config.seekSourceRevision==revision?0:config.seekRevision;
   } else if(config.stopRevision!=appliedStop) {
    player->stop();appliedStop=config.stopRevision;
   }
   // Source teardown may have blocked while the GUI selected another card.
   // Skip intermediate sources and refresh all desired flags before playing.
   {QMutexLocker lock(&s->mutex);if(config.version!=s->desired.version)continue;}
   if(player->playbackRate()!=config.rate)player->setPlaybackRate(config.rate);

   configureTap(config,sourceChanged);
   updateMute();
   if(config.seekSourceRevision==revision && config.seekRevision!=appliedSeek && player->isSeekable()) {
#ifdef HONGGUO_ENABLE_PROBE
    mediaEvent(s,"seek",revision,{{"position_ms",config.seek},{"seek_revision",qulonglong(config.seekRevision)}});
#endif
    player->setPosition(config.seek);appliedSeek=config.seekRevision;
   }
   if(config.transport==QMediaPlayer::PlayingState && !config.source.isEmpty())player->play();
   else if(config.transport==QMediaPlayer::PausedState)player->pause();
   else if(player->playbackState()!=QMediaPlayer::StoppedState)player->stop();
   publish();
   {QMutexLocker lock(&s->mutex);if(config.version!=s->desired.version)continue;s->workPosted=false;return;}
  }
 }
private:
 void ensurePlayer() {
  if(player)return;
  player=new QMediaPlayer(this);audio=new QAudioOutput(player);audio->setMuted(true);player->setAudioOutput(audio);
  frames=new QVideoSink(player);player->setVideoSink(frames);
  connect(gui,&MediaController::processedAudioState,this,[this](int epoch,bool active){
   if(epoch!=s->tapEpoch || tapSourceRevision!=s->sourceRevision)return;
   processedReady=active;updateMute();
   if(!active)retireTap(epoch);
  });
  connect(player,&QMediaPlayer::playbackRateChanged,this,[this]{publishTransport();});
  connect(player,&QMediaPlayer::positionChanged,this,[this]{publish();});
  connect(player,&QMediaPlayer::durationChanged,this,[this]{publish();});
  connect(player,&QMediaPlayer::seekableChanged,this,[this]{
   publish();
   if(changing || !player->isSeekable())return;
   bool post=false;{QMutexLocker lock(&s->mutex);if(!s->workPosted){s->workPosted=true;post=true;}}
   if(post)QMetaObject::invokeMethod(this,[this]{process();},Qt::QueuedConnection);
  });
  connect(player,&QMediaPlayer::playbackStateChanged,this,[this]{publish();});
  connect(player,&QMediaPlayer::mediaStatusChanged,this,[this]{publish();});
  connect(player,&QMediaPlayer::errorOccurred,this,[this]{
#ifdef HONGGUO_ENABLE_PROBE
   mediaEvent(s,"error",changing?diagnosticSourceRevision:revision,{{"changing_source",changing},{"code",int(player->error())},{"status",int(player->mediaStatus())},{"position_ms",player->position()},{"produced",qulonglong(s->sourceProduced.load())},{"delivered",qulonglong(s->sourceDelivered.load())}});
#endif
   publish(true);
  });
 }
 void publish(bool errorEvent=false) {
  if(changing || !revision || revision!=s->sourceRevision || !s->alive)return;
  publishTransport();
  MediaSnapshot state{revision,player->position(),player->duration(),player->isSeekable(),player->playbackState(),player->mediaStatus(),player->error(),player->errorString()};
  QMetaObject::invokeMethod(gui,[gui=gui,state,errorEvent]{gui->applySnapshot(state,errorEvent);},Qt::QueuedConnection);
 }
 void forwardFrame(const QVideoFrame &frame,quint64 token) {
  if(!s->alive || token!=s->sourceRevision || token!=s->nativeRevision)return;
#ifdef HONGGUO_ENABLE_PROBE
  bool firstProduced=false;
#endif
  bool post=false;
  {QMutexLocker lock(&s->mutex);
   // Recheck after acquiring the mailbox: a source change can win the lock
   // after the fast guard, and an old frame must not replace a newer one.
   if(!s->alive || token!=s->sourceRevision || token!=s->nativeRevision)return;
#ifdef HONGGUO_ENABLE_PROBE
   if(frame.isValid()) { s->sourceProduced++;firstProduced=s->firstFrameRevision.exchange(token)!=token; }
#endif
   if(s->framePosted)s->dropped++;s->frame=frame;s->frameRevision=token;
   if(!s->framePosted){s->framePosted=true;post=true;}
  }
#ifdef HONGGUO_ENABLE_PROBE
  if(firstProduced)mediaEvent(s,"first-produced",token);
#endif
  if(post)QMetaObject::invokeMethod(gui,[gui=gui]{gui->drainFrame();},Qt::QueuedConnection);
 }
 void updateMute() {
  bool muted;{QMutexLocker lock(&s->mutex);muted=s->desired.muted;}
  const bool effective=muted || processedReady;
  audio->setMuted(effective);s->processedAudio=processedReady;s->actualMuted=effective;
 }
 void publishTransport(bool force=false) {
  if(!tap || changing || revision!=s->sourceRevision)return;
  const bool playing=player->isPlaying();const auto rate=player->playbackRate();
  if(force || transportEpoch!=tapEpoch || transportPlaying!=playing || transportRate!=rate) {
   transportEpoch=tapEpoch;transportPlaying=playing;transportRate=rate;
   emit gui->audioTransport(tapEpoch,playing,rate);
  }
 }
 void retireTap(int epoch) {
  if(epoch!=tapEpoch)return;
  if(audioLive)audioLive->store(false);
  processedReady=false;updateMute();
  emit gui->audioTransport(epoch,false,player->playbackRate());
  // Do not destroy a buffer output from inside its own signal activation.
  QMetaObject::invokeMethod(this,[this,epoch]{
   if(epoch!=tapEpoch)return;
   player->setAudioBufferOutput(nullptr);delete tap;tap=nullptr;s->tapActive=false;
  },Qt::QueuedConnection);
 }
 void configureTap(const MediaConfig &config,bool sourceChanged) {
  if(!sourceChanged && tapSourceRevision==revision && tapEnabled==config.tap && tapEpoch==config.tapEpoch)return;
  if(audioLive)audioLive->store(false);
  player->setAudioBufferOutput(nullptr);delete tap;tap=nullptr;
  tapEnabled=config.tap;tapEpoch=config.tapEpoch;tapSourceRevision=revision;s->tapActive=false;processedReady=false;
  if(!config.tap)return;
  audioLive=std::make_shared<std::atomic_bool>(true);
  QAudioFormat format;format.setSampleRate(48000);format.setChannelCount(2);format.setSampleFormat(QAudioFormat::Int16);
  tap=new QAudioBufferOutput(format,player);
  const auto token=revision;const int epoch=config.tapEpoch;auto live=audioLive;
  connect(tap,&QAudioBufferOutput::audioBufferReceived,this,[this,token,epoch,live](const QAudioBuffer &buffer){
   if(!s->alive || !*live || token!=s->sourceRevision || epoch!=s->tapEpoch)return;
   if(s->audioPending.fetch_add(1)>=16) {
    s->audioPending.fetch_sub(1);
    if(!s->overflowPosted.exchange(true)) {
     s->audioOverflows++;
     retireTap(epoch);
     QMetaObject::invokeMethod(gui,[gui=gui,shared=s,token,epoch]{if(token==shared->sourceRevision && epoch==shared->tapEpoch)emit gui->audioTapOverflow(epoch);},Qt::QueuedConnection);
    }
    return;
   }
   // The queued DSP event owns this lease, including when the receiver is
   // destroyed or the packet is rejected. No audio packet visits the GUI.
   auto lease=std::shared_ptr<void>(s.get(),[shared=s](void*){shared->audioPending.fetch_sub(1);});
   emit gui->audioPacketReady(MediaAudioPacket{buffer,epoch,std::move(lease),live});
  });
  player->setAudioBufferOutput(tap);s->tapActive=true;publishTransport(true);
 }
 std::shared_ptr<MediaShared> s;
 MediaController *gui;
 QMediaPlayer *player=nullptr;
 QAudioOutput *audio=nullptr;
 QVideoSink *frames=nullptr;
 QAudioBufferOutput *tap=nullptr;
 QMetaObject::Connection frameConnection,subtitleConnection;
#ifdef HONGGUO_ENABLE_PROBE
 quint64 diagnosticSourceRevision=0;
#endif
 quint64 revision=0,appliedStop=0,appliedSeek=0,tapSourceRevision=0;
 bool changing=false,tapEnabled=false,processedReady=false,transportPlaying=false;
 int transportEpoch=-1;
 qreal transportRate=1;
 std::shared_ptr<std::atomic_bool> audioLive;
 int tapEpoch=0;
};

MediaController::MediaController(QObject *parent):QObject(parent),m_shared(std::make_shared<MediaShared>()) {
#ifdef HONGGUO_ENABLE_PROBE
 m_threaded=qEnvironmentVariable("HONGGUO_QT_MEDIA_THREAD")!="0";
#endif
 qRegisterMetaType<MediaAudioPacket>();
 m_thread.setObjectName("hongguo-media-owner");
}
MediaController::~MediaController() {
 m_shared->alive=false;m_shared->sourceRevision++;m_shared->nativeRevision=0;
 if(m_worker) {
  auto *worker=m_worker;
  if(m_threaded)QMetaObject::invokeMethod(worker,[worker]{delete worker;},Qt::BlockingQueuedConnection);
  else delete worker;
 }
 m_thread.quit();m_thread.wait();
}
void MediaController::schedule() {
 if(!m_worker) {
  m_worker=new MediaWorker(m_shared,this);
  if(m_threaded){m_worker->moveToThread(&m_thread);m_thread.start();}
 }
 bool post=false;
 {QMutexLocker lock(&m_shared->mutex);++m_shared->desired.version;if(!m_shared->workPosted){m_shared->workPosted=true;post=true;}}
 if(post)QMetaObject::invokeMethod(m_worker,[w=m_worker]{w->process();},Qt::QueuedConnection);
}
void MediaController::setSource(const QUrl &value) {
 m_source=value;
 {QMutexLocker lock(&m_shared->mutex);auto &c=m_shared->desired;c.source=value;c.sourceRevision=++m_shared->sourceRevision;m_shared->frame=QVideoFrame{};}
 m_subtitle.clear();
 if(m_displaySink){m_displaySink->setSubtitleText({});m_displaySink->setVideoFrame(QVideoFrame{});}
 m_position=0;m_duration=0;m_seekable=false;m_error=QMediaPlayer::NoError;m_errorString.clear();m_status=value.isEmpty()?QMediaPlayer::NoMedia:QMediaPlayer::LoadingMedia;
 setCachedState(QMediaPlayer::StoppedState);
 emit positionChanged(0);emit durationChanged(0);emit seekableChanged(false);emit errorChanged();emit mediaStatusChanged(m_status);emit sourceChanged();
 schedule();
}
void MediaController::setVideoOutput(QObject *output) {
 if(m_videoOutput==output)return;
 m_videoOutput=output;
 m_displaySink=qobject_cast<QVideoSink*>(output);
 if(!m_displaySink && output)m_displaySink=output->property("videoSink").value<QVideoSink*>();
 if(m_displaySink)m_displaySink->setSubtitleText(m_subtitle);
 emit videoOutputChanged();
}
void MediaController::setMuted(bool value) {
 if(m_muted==value)return;m_muted=value;
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.muted=value;}
 schedule();emit mutedChanged();
}
void MediaController::setPosition(qint64 value) {
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.seek=std::max<qint64>(0,value);++m_shared->desired.seekRevision;m_shared->desired.seekSourceRevision=m_shared->sourceRevision;}
 schedule();
}
void MediaController::setPlaybackRate(qreal value) {
 if(!std::isfinite(value)||value<=0||m_rate==value)return;m_rate=value;
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.rate=value;}
 schedule();emit playbackRateChanged(value);
}
void MediaController::setAudioTap(bool enabled,int epoch) {
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.tap=enabled;m_shared->desired.tapEpoch=epoch;m_shared->tapEpoch=epoch;m_shared->overflowPosted=false;}
 schedule();
}
void MediaController::play() {
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.transport=QMediaPlayer::PlayingState;}
 schedule();
}
void MediaController::pause() {
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.transport=QMediaPlayer::PausedState;}
 schedule();
}
void MediaController::stop() {
 {QMutexLocker lock(&m_shared->mutex);m_shared->desired.transport=QMediaPlayer::StoppedState;++m_shared->desired.stopRevision;}
 schedule();
}
void MediaController::setCachedState(QMediaPlayer::PlaybackState state) {
 if(m_state!=state){m_state=state;emit playbackStateChanged(state);}
}
void MediaController::applySnapshot(const MediaSnapshot &s,bool errorEvent) {
 if(s.revision!=m_shared->sourceRevision)return;
 const bool pos=m_position!=s.position,duration=m_duration!=s.duration,seek=m_seekable!=s.seekable;
 const bool state=m_state!=s.state,status=m_status!=s.status,error=m_error!=s.error||m_errorString!=s.message;
 // Publish one coherent snapshot. A QML notifier can synchronously start the
 // next episode; never resume applying the old snapshot after that callback.
 m_position=s.position;m_duration=s.duration;m_seekable=s.seekable;m_state=s.state;m_status=s.status;m_error=s.error;m_errorString=s.message;
 if(duration)emit durationChanged(m_duration);
 if(s.revision!=m_shared->sourceRevision)return;
 if(seek)emit seekableChanged(m_seekable);
 if(s.revision!=m_shared->sourceRevision)return;
 if(pos)emit positionChanged(m_position);
 if(s.revision!=m_shared->sourceRevision)return;
 if(state)emit playbackStateChanged(m_state);
 if(s.revision!=m_shared->sourceRevision)return;
 if(status)emit mediaStatusChanged(m_status);
 if(s.revision!=m_shared->sourceRevision)return;
 if(error)emit errorChanged();
 if(s.revision!=m_shared->sourceRevision)return;
 if(errorEvent)emit errorOccurred(s.error,s.message);
#ifdef HONGGUO_ENABLE_PROBE
 emit statisticsChanged();
#endif
}
void MediaController::drainFrame() {
 QVideoFrame frame;quint64 revision;
 {QMutexLocker lock(&m_shared->mutex);frame=std::move(m_shared->frame);revision=m_shared->frameRevision;m_shared->framePosted=false;}
 if(revision!=m_shared->sourceRevision || !m_displaySink)return;
 if(!frame.isValid()){m_displaySink->setVideoFrame(frame);return;}
 m_shared->frames++;if(frame.handleType()!=QVideoFrame::NoHandle)m_shared->gpuFrames++;
#ifdef HONGGUO_ENABLE_PROBE
 const bool observe=m_shared->observeFrame.exchange(false);
 if(observe)m_shared->interopBefore=int(frame.handleType());
#endif
 m_displaySink->setVideoFrame(frame);
#ifdef HONGGUO_ENABLE_PROBE
 if(revision==m_shared->sourceRevision && revision==m_shared->nativeRevision && m_shared->sourceDelivered.fetch_add(1)==0)mediaEvent(m_shared,"first-delivered",revision);
 if(observe)if(auto *item=qobject_cast<QQuickItem*>(m_videoOutput.data());item && item->window()) {
  auto shared=m_shared;
  item->window()->scheduleRenderJob(QRunnable::create([shared,frame,revision]{
   if(shared->alive && shared->sourceRevision==revision)shared->interopAfter=int(frame.handleType());
  }),QQuickWindow::AfterRenderingStage);
 }
#endif
}
void MediaController::applySubtitle(const QString &text,quint64 revision) {
 if(revision!=m_shared->sourceRevision)return;
 m_subtitle=text;if(m_displaySink)m_displaySink->setSubtitleText(text);
}
void MediaController::observeFrameInterop() {
#ifdef HONGGUO_ENABLE_PROBE
 m_shared->interopBefore=-1;m_shared->interopAfter=-1;m_shared->observeFrame=true;
#endif
}
quint64 MediaController::statisticsReadCount() const {
#ifdef HONGGUO_ENABLE_PROBE
 return m_shared->statisticsReads.load();
#else
 return 0;
#endif
}
QVariantMap MediaController::statistics() const {
#ifdef HONGGUO_ENABLE_PROBE
 m_shared->statisticsReads++;
#endif
 QVariantMap result={{"threaded",m_threaded},{"source_revision",qulonglong(m_shared->sourceRevision.load())},{"native_revision",qulonglong(m_shared->nativeRevision.load())},{"loads",qulonglong(m_shared->loads.load())},{"source_ms",m_shared->sourceMs.load()},{"frames",qulonglong(m_shared->frames.load())},{"producer_gpu_frames",qulonglong(m_shared->gpuFrames.load())},{"interop_before",m_shared->interopBefore.load()},{"interop_after",m_shared->interopAfter.load()},{"coalesced_frames",qulonglong(m_shared->dropped.load())},{"tap_active",m_shared->tapActive.load()},{"audio_pending",m_shared->audioPending.load()},{"audio_overflows",m_shared->audioOverflows.load()},{"processed_audio",m_shared->processedAudio.load()},{"native_muted",m_shared->actualMuted.load()}};
#ifdef HONGGUO_ENABLE_PROBE
 {QMutexLocker lock(&m_shared->mutex);result.insert("events",m_shared->events);}
 result.insert("source_produced",qulonglong(m_shared->sourceProduced.load()));
 result.insert("source_delivered",qulonglong(m_shared->sourceDelivered.load()));
#endif
 return result;
}

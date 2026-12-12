#include "dialogueaudio.h"
#include "mediacontroller.h"
#include <QAudioBuffer>
#include <QAudioSink>
#include <QAudioDevice>
#include <QMediaDevices>
#include <QFile>
#include <QTimer>
#include <QIODevice>
#include <QElapsedTimer>
#include "gtcrn_audio.h"
#include "third_party/sonic/sonic.h"
#include <algorithm>
#include <cmath>

class DialogueWorker final : public QObject {
 Q_OBJECT
public:
 int generation=0,level=0;
 double rate=1;
 bool playing=false,startedNotified=false;
 QAudioFormat format;
 std::unique_ptr<GtcrnAudio> model;
 sonicStream tempo=nullptr;
 QAudioSink *sink=nullptr;
 QIODevice *output=nullptr;
 QByteArray weights,pending;
 QTimer pump;
 qint64 lastEnd=-1;
 QElapsedTimer reportClock;
 DialogueWorker() {
  pump.setInterval(5);
  connect(&pump,&QTimer::timeout,this,[this]{if(!drain()){emit failed("音频输出失败，已恢复原声",generation);clear();level=0;}});
  reportClock.start();
 }
 ~DialogueWorker() override {clear();}
 void clear() {
  pump.stop();pending.clear();lastEnd=-1;startedNotified=false;output=nullptr;
  delete sink;sink=nullptr;model.reset();
  if(tempo){sonicDestroyStream(tempo);tempo=nullptr;}
 }
 void configure(int gen,int mix,double speed,bool running) {
  clear();generation=gen;level=mix;rate=speed;playing=running;
 }
 void setPlaying(bool value) {
  playing=value;
  if(!value)pump.stop();
  if(sink) {if(value){sink->resume();if(!drain()){emit failed("音频输出失败，已恢复原声",generation);clear();level=0;}}else sink->suspend();}
 }
 bool drain() {
  if(!output || !playing)return true;
  while(!pending.isEmpty() && sink->bytesFree()>0) {
   const auto count=output->write(pending.constData(),std::min<qsizetype>(pending.size(),sink->bytesFree()));
   if(count<0)return false;
   if(count==0)break;
   pending.remove(0,count);
  }
  if(pending.isEmpty())pump.stop();else if(!pump.isActive())pump.start();
  return true;
 }
 bool initialize(const QAudioFormat &f) {
  clear();format=f;
  const auto device=QMediaDevices::defaultAudioOutput();
  if(device.isNull() || !device.isFormatSupported(format))throw std::runtime_error("当前音频设备不支持人声处理格式");
  if(weights.isEmpty()) {
   QFile file(":/audio/gtcrn.weights");
   if(!file.open(QIODevice::ReadOnly))throw std::runtime_error("人声模型加载失败");
   weights=file.readAll();
  }
  model=std::make_unique<GtcrnAudio>(weights.constData(),size_t(weights.size()),format.sampleRate(),format.channelCount());
  model->setMix(level);
  tempo=sonicCreateStream(format.sampleRate(),format.channelCount());
  if(!tempo)throw std::runtime_error("倍速处理初始化失败");
  sonicSetSpeed(tempo,float(rate));
  sink=new QAudioSink(device,format,this);
  sink->setBufferFrameCount(format.sampleRate()/20);
  output=sink->start();
  if(!output || sink->error()!=QtAudio::NoError)throw std::runtime_error("音频设备启动失败");
  if(!playing)sink->suspend();
  return true;
 }
 void consume(QAudioBuffer buffer,int gen,const std::shared_ptr<std::atomic_bool> &live) {
  if(gen!=generation || !level)return;
  if(!*live){clear();level=0;return;}
  try {
   if(!buffer.isValid()) {
    if(!model)return;
    auto tail=model->push(nullptr,0,true);write(tail,true);return;
   }
   const auto f=buffer.format();
   if(f.sampleFormat()!=QAudioFormat::Int16)throw std::runtime_error("解码器返回了不支持的人声处理格式");
   const auto pts=buffer.startTime();
   if(!model || f!=format || (pts>=0 && lastEnd>=0 && std::abs(pts-lastEnd)>250000))initialize(f);
   lastEnd=pts<0?-1:pts+buffer.duration();
   model->setMix(level);sonicSetSpeed(tempo,float(rate));
   auto pcm=model->push(buffer.constData<int16_t>(),size_t(buffer.frameCount()));
   if(!*live){clear();level=0;return;}
   write(pcm,false);
   if(reportClock.elapsed()>250) {
    emit statistics({{"blocks",qulonglong(model->blocks)},{"processing_ms",model->processingMs},
      {"queued_ms",double(pending.size())*1000/format.bytesPerFrame()/format.sampleRate()},
      {"sample_rate",format.sampleRate()},{"channels",format.channelCount()}},generation);
    reportClock.restart();
   }
  }catch(const std::exception &e){emit failed(QString::fromUtf8(e.what()),generation);clear();level=0;}
 }
 void write(const std::vector<int16_t> &pcm,bool end) {
  const auto channels=format.channelCount();
  if(!pcm.empty() && !sonicWriteShortToStream(tempo,const_cast<short*>(pcm.data()),int(pcm.size()/channels)))throw std::runtime_error("倍速处理失败");
  if(end && !sonicFlushStream(tempo))throw std::runtime_error("音频尾帧处理失败");
  const int frames=sonicSamplesAvailable(tempo);
  if(frames>0) {
   const auto previous=pending.size();pending.resize(previous+frames*format.bytesPerFrame());
   const int got=sonicReadShortFromStream(tempo,reinterpret_cast<short*>(pending.data()+previous),frames);
   pending.resize(previous+got*format.bytesPerFrame());
   if(pending.size()>format.bytesForDuration(500000))throw std::runtime_error("人声处理跟不上播放，已恢复原声");
   if(!drain())throw std::runtime_error("音频输出失败，已恢复原声");
   if(!startedNotified){startedNotified=true;emit started(generation);}
  }
 }
signals:
 void started(int generation);
 void failed(QString message,int generation);
 void statistics(QVariantMap values,int generation);
};

DialogueAudio::DialogueAudio(QObject *parent):QObject(parent),m_worker(new DialogueWorker) {
 m_worker->moveToThread(&m_thread);
 // QTimer is a value member: move it too, without giving it QObject ownership.
 m_worker->pump.moveToThread(&m_thread);
 connect(&m_thread,&QThread::finished,m_worker,&QObject::deleteLater);
 connect(m_worker,&DialogueWorker::started,this,[this](int gen){if(gen==m_generation && !m_active){m_active=true;emit changed();}});
 connect(m_worker,&DialogueWorker::failed,this,&DialogueAudio::fail);
 connect(m_worker,&DialogueWorker::statistics,this,[this](QVariantMap values,int gen){if(gen==m_generation){m_statistics=values;emit changed();}});
 m_thread.start();
}
DialogueAudio::~DialogueAudio() {
 if(m_player)m_player->setAudioTap(false,++m_generation);
 m_thread.quit();m_thread.wait();
}
void DialogueAudio::fail(QString message,int gen) {
 if(gen!=m_generation)return;
 m_error=message;m_active=false;
 ++m_generation;
 if(m_player)m_player->setAudioTap(false,m_generation);
 QMetaObject::invokeMethod(m_worker,[w=m_worker,gen=m_generation]{w->configure(gen,0,1,false);});
 emit changed();
}
void DialogueAudio::attach(QObject *object) {
 auto *player=qobject_cast<MediaController*>(object);
 if(m_player==player)return;
 if(m_player){m_player->setAudioTap(false,++m_generation);disconnect(m_player,nullptr,this,nullptr);}
 disconnect(m_readyConnection);disconnect(m_failedConnection);disconnect(m_packetConnection);disconnect(m_transportConnection);
 m_player=player;
 if(player) {
  connect(player,&MediaController::sourceChanged,this,[this]{configure();});
  m_packetConnection=connect(player,&MediaController::audioPacketReady,m_worker,[w=m_worker](const MediaAudioPacket &packet){w->consume(packet.buffer,packet.epoch,packet.live);});
  m_transportConnection=connect(player,&MediaController::audioTransport,m_worker,[w=m_worker](int gen,bool playing,qreal rate){if(gen==w->generation){w->rate=rate;w->setPlaying(playing);}});
  m_readyConnection=connect(m_worker,&DialogueWorker::started,player,[player](int gen){emit player->processedAudioState(gen,true);},Qt::DirectConnection);
  m_failedConnection=connect(m_worker,&DialogueWorker::failed,player,[player](const QString&,int gen){emit player->processedAudioState(gen,false);},Qt::DirectConnection);
  connect(player,&MediaController::audioTapOverflow,this,[this](int gen){fail("人声处理排队过长，已恢复原声",gen);});
 }
 configure();
}
void DialogueAudio::setMix(int value) {
 if(value<0 || value>100 || value%20)return;
 if(value==m_mix && m_error.isEmpty())return;
 const bool restart=m_mix==0 || value==0 || !m_error.isEmpty();
 m_mix=value;m_error.clear();
 if(restart)configure();
 else QMetaObject::invokeMethod(m_worker,[w=m_worker,value]{w->level=value;});
 emit changed();
}
void DialogueAudio::setMuted(bool value) {if(m_muted==value)return;m_muted=value;configure();emit changed();}
void DialogueAudio::configure() {
 const int gen=++m_generation,level=m_muted?0:m_mix;
 m_active=false;m_error.clear();m_statistics.clear();
 const double rate=m_player?m_player->playbackRate():1;
 const bool playing=m_player && m_player->isPlaying();
 QMetaObject::invokeMethod(m_worker,[w=m_worker,gen,level,rate,playing]{w->configure(gen,level,rate,playing);});
 if(m_player)m_player->setAudioTap(level>0,gen);
 emit changed();
}
#include "dialogueaudio.moc"

#pragma once
#include <QObject>
#include <QPointer>
#include <QThread>
#include <QUrl>
#include <QVariantMap>
#include <QMediaPlayer>
#include <QAudioBuffer>
#include <memory>
#include <atomic>
class QVideoSink;
class MediaWorker;
struct MediaShared;
struct MediaSnapshot;

struct MediaAudioPacket {
 QAudioBuffer buffer;
 int epoch=0;
 std::shared_ptr<void> lease;
 std::shared_ptr<std::atomic_bool> live;
};
Q_DECLARE_METATYPE(MediaAudioPacket)

// GUI-owned facade. Native media objects are created, used and destroyed in
// the media owner thread; no QML getter reads the native player across threads.
class MediaController final : public QObject {
 Q_OBJECT
 Q_PROPERTY(QUrl source READ source WRITE setSource NOTIFY sourceChanged)
 Q_PROPERTY(QObject* videoOutput READ videoOutput WRITE setVideoOutput NOTIFY videoOutputChanged)
 Q_PROPERTY(bool muted READ muted WRITE setMuted NOTIFY mutedChanged)
 Q_PROPERTY(qint64 position READ position WRITE setPosition NOTIFY positionChanged)
 Q_PROPERTY(qint64 duration READ duration NOTIFY durationChanged)
 Q_PROPERTY(bool seekable READ seekable NOTIFY seekableChanged)
 Q_PROPERTY(qreal playbackRate READ playbackRate WRITE setPlaybackRate NOTIFY playbackRateChanged)
 Q_PROPERTY(QMediaPlayer::PlaybackState playbackState READ playbackState NOTIFY playbackStateChanged)
 Q_PROPERTY(QMediaPlayer::MediaStatus mediaStatus READ mediaStatus NOTIFY mediaStatusChanged)
 Q_PROPERTY(QMediaPlayer::Error error READ error NOTIFY errorChanged)
 Q_PROPERTY(QString errorString READ errorString NOTIFY errorChanged)
 Q_PROPERTY(QVariantMap statistics READ statistics NOTIFY statisticsChanged)
public:
 explicit MediaController(QObject *parent=nullptr);
 ~MediaController() override;
 QUrl source() const {return m_source;}
 QObject *videoOutput() const {return m_videoOutput;}
 bool muted() const {return m_muted;}
 qint64 position() const {return m_position;}
 qint64 duration() const {return m_duration;}
 bool seekable() const {return m_seekable;}
 qreal playbackRate() const {return m_rate;}
 QMediaPlayer::PlaybackState playbackState() const {return m_state;}
 QMediaPlayer::MediaStatus mediaStatus() const {return m_status;}
 QMediaPlayer::Error error() const {return m_error;}
 QString errorString() const {return m_errorString;}
 bool isPlaying() const {return m_state==QMediaPlayer::PlayingState;}
 QVariantMap statistics() const;
 quint64 statisticsReadCount() const;
 void setSource(const QUrl &source);
 void setVideoOutput(QObject *output);
 void setMuted(bool muted);
 void setPosition(qint64 position);
 void setPlaybackRate(qreal rate);
 void setAudioTap(bool enabled,int epoch);
 Q_INVOKABLE void observeFrameInterop();
 Q_INVOKABLE void play();
 Q_INVOKABLE void pause();
 Q_INVOKABLE void stop();
signals:
 void sourceChanged();
 void videoOutputChanged();
 void mutedChanged();
 void positionChanged(qint64 position);
 void durationChanged(qint64 duration);
 void seekableChanged(bool seekable);
 void playbackRateChanged(qreal rate);
 void playbackStateChanged(QMediaPlayer::PlaybackState state);
 void mediaStatusChanged(QMediaPlayer::MediaStatus status);
 void errorChanged();
 void errorOccurred(QMediaPlayer::Error error,const QString &message);
 void audioPacketReady(const MediaAudioPacket &packet);
 void audioTransport(int epoch,bool playing,qreal rate);
 void processedAudioState(int epoch,bool active);
 void audioTapOverflow(int epoch);
 void statisticsChanged();
private:
 friend class MediaWorker;
 void schedule();
 void applySnapshot(const MediaSnapshot &snapshot,bool errorEvent);
 void drainFrame();
 void applySubtitle(const QString &text,quint64 revision);
 void setCachedState(QMediaPlayer::PlaybackState state);
 std::shared_ptr<MediaShared> m_shared;
 QThread m_thread;
 MediaWorker *m_worker=nullptr;
 bool m_threaded=true,m_muted=true,m_seekable=false;
 QUrl m_source;
 QPointer<QObject> m_videoOutput;
 QPointer<QVideoSink> m_displaySink;
 qint64 m_position=0,m_duration=0;
 qreal m_rate=1;
 QMediaPlayer::PlaybackState m_state=QMediaPlayer::StoppedState;
 QMediaPlayer::MediaStatus m_status=QMediaPlayer::NoMedia;
 QMediaPlayer::Error m_error=QMediaPlayer::NoError;
 QString m_errorString,m_subtitle;
};

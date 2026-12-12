#pragma once
#include <QObject>
#include <QPointer>
#include <QThread>
#include <QVariantMap>
#include <memory>
#include <atomic>
class MediaController;
class QAudioBuffer;
class DialogueWorker;

// No PCM tap, inference or additional output device is active at mix=0.
class DialogueAudio final : public QObject {
 Q_OBJECT
 Q_PROPERTY(int mix READ mix WRITE setMix NOTIFY changed)
 Q_PROPERTY(bool muted READ muted WRITE setMuted NOTIFY changed)
 Q_PROPERTY(bool active READ active NOTIFY changed)
 Q_PROPERTY(QString error READ error NOTIFY changed)
 Q_PROPERTY(QVariantMap statistics READ statistics NOTIFY changed)
public:
 explicit DialogueAudio(QObject *parent=nullptr);
 ~DialogueAudio() override;
 Q_INVOKABLE void attach(QObject *player);
 Q_INVOKABLE void retry() { configure(); }
 int mix() const {return m_mix;}
 bool muted() const {return m_muted;}
 bool active() const {return m_active;}
 QString error() const {return m_error;}
 QVariantMap statistics() const {return m_statistics;}
 void setMix(int value);
 void setMuted(bool value);
signals:
 void changed();
private:
 void configure();
 void fail(QString message,int generation);
 QPointer<MediaController> m_player;
 QThread m_thread;
 DialogueWorker *m_worker;
 QMetaObject::Connection m_readyConnection,m_failedConnection,m_packetConnection,m_transportConnection;
 int m_mix=0,m_generation=0;
 bool m_muted=true,m_active=false;
 QString m_error;
 QVariantMap m_statistics;
};

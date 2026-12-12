#pragma once
#include <QObject>
#include <memory>
#include "contentconverter.h"
#include "offlinelibrary.h"
#include <QElapsedTimer>
#include <QPointer>
#include <QSize>
#include <QNetworkAccessManager>
#include <QSettings>
#include <QVariantMap>
#include <QFutureWatcher>
#include <QThreadPool>
class QQuickItem;
class Runtime : public QObject {
 Q_OBJECT
 Q_PROPERTY(bool tlsAvailable READ tlsAvailable CONSTANT)
 Q_PROPERTY(bool desktop READ desktop CONSTANT)
 Q_PROPERTY(bool windowedInput READ windowedInput CONSTANT)
 Q_PROPERTY(OfflineLibrary *offline READ offline CONSTANT)
 Q_PROPERTY(bool n3Edition READ n3Edition CONSTANT)
 Q_PROPERTY(QString mediaBackend READ mediaBackend CONSTANT)
 Q_PROPERTY(QString platform READ platform CONSTANT)
 Q_PROPERTY(bool probeEnabled READ probeEnabled CONSTANT)
 Q_PROPERTY(bool motionTrace READ motionTrace NOTIFY motionTraceChanged)
 Q_PROPERTY(QObject *springClock READ springClock WRITE setSpringClock NOTIFY springClockChanged)
 Q_PROPERTY(QString baseUrl READ baseUrl NOTIFY startupChanged)
 Q_PROPERTY(QString startupError READ startupError NOTIFY startupChanged)
 Q_PROPERTY(bool ready READ ready NOTIFY startupChanged)
 Q_PROPERTY(QString locale READ locale NOTIFY preferenceChanged)
public:
 explicit Runtime(QObject *parent=nullptr);
 Q_INVOKABLE QObject *trackMaterialCoordinates(QQuickItem *item,QQuickItem *scene,QObject *owner);
 struct MotionSample {double dt=0;double firstWait=0;int steps=0;int fresh=0;};
 bool motionTrace() const{return m_motionTrace;}
 QObject *springClock() const{return m_springClock.data();}
 void setSpringClock(QObject *clock){if(m_springClock!=clock){m_springClock=clock;emit springClockChanged();}}
 Q_INVOKABLE double animationTime() const{return m_animationClock.nsecsElapsed()/1e9;}
 void setMotionTrace(bool enabled){enabled=enabled && probeEnabled();if(m_motionTrace!=enabled){m_motionTrace=enabled;clearMotionSteps();emit motionTraceChanged();}}
 Q_INVOKABLE void noteMotionStep(double dt,double firstWait,const QString &label){if(m_motionTrace){if(dt>m_motion.dt)m_motion.dt=dt;++m_motion.steps;if(firstWait>=0){++m_motion.fresh;if(firstWait>m_motion.firstWait)m_motion.firstWait=firstWait;if(!label.isEmpty())emit motionFirstStep(label,firstWait,dt);}}}
 MotionSample takeMotionSteps(){const auto out=m_motion;clearMotionSteps();return out;}
 void clearMotionSteps(){m_motion={};}
 bool probeEnabled() const {
#ifdef HONGGUO_ENABLE_PROBE
  return true;
#else
  return false;
#endif
 }
 bool n3Edition() const {
#ifdef HONGGUO_N3_BRIDGE
  return true;
#else
  return false;
#endif
 }
 bool desktop() const {
#ifdef Q_OS_ANDROID
 return false;
#else
 return true;
#endif
 }
 bool windowedInput() const;
 OfflineLibrary *offline() const { return m_offline; }
 QString platform() const {
#ifdef Q_OS_ANDROID
 return "android";
#elif defined(Q_OS_MACOS)
 return "darwin";
#elif defined(Q_OS_IOS)
 return "ios";
#elif defined(Q_OS_WIN)
 return "windows";
#else
 return "linux";
#endif
 }
 QString mediaBackend() const {return qEnvironmentVariable("QT_MEDIA_BACKEND","ffmpeg");}
 QString baseUrl() const { return base; }
 QString startupError() const { return error; }
 bool ready() const { return !base.isEmpty(); }
 Q_INVOKABLE void start();
 Q_INVOKABLE void setKeepAwake(bool enabled);
 Q_PROPERTY(bool picoCinema READ picoCinema CONSTANT)
 bool picoCinema() const;
 Q_INVOKABLE void launchPicoCinema(const QString &data);
 Q_INVOKABLE QString takePicoCinemaResult();
 int catalogParseJobs() const{return m_catalogParseJobs;}
 Q_INVOKABLE QSize videoPresentationSize(QObject *sink);
 bool tlsAvailable() const;
 Q_INVOKABLE QString resolve(QString path) { return QUrl(base).resolved(QUrl(path)).toString(); }
 Q_INVOKABLE int request(QString path, QVariantMap query, QVariantMap body, QString method, QObject *owner=nullptr);
 QString locale() const { return settings->value("locale","zh-CN").toString(); }
 Q_INVOKABLE QVariantList thirdPartyLicenses() const;
 Q_INVOKABLE QString licenseDocument(const QString &id) const;
 Q_INVOKABLE QString translate(QString text, QString language);
 Q_INVOKABLE QVariant preference(QString key, QVariant fallback);
 Q_INVOKABLE QObject *requestScope() { return new QObject(this); }
 Q_INVOKABLE void cancelScope(QObject *scope) { if(scope && scope!=this) { auto *p=scope; while(p && p!=this) p=p->parent(); if(p==this) delete scope; } }
 Q_INVOKABLE void adoptScope(QObject *scope,QObject *owner) { if(scope && owner && scope->parent()==this && owner->parent()==this) scope->setParent(owner); }
 Q_INVOKABLE void setPreference(QString key,QVariant value);
 Q_PROPERTY(QString version READ version CONSTANT)
 QString version() const;
signals:
 void springClockChanged();
 void motionFirstStep(QString label,double waitMs,double dt);
 void motionTraceChanged();
 void startupChanged();
 void preferenceChanged();
 void response(int id, QVariantMap data, QString error);
private:
 OfflineLibrary *m_offline = nullptr;
 QPointer<QObject> m_springClock;
 bool m_motionTrace=false;
 QElapsedTimer m_animationClock;
 MotionSample m_motion;
 ContentConverter contentConverter;
 QString base,error;

 QNetworkAccessManager network;
 std::unique_ptr<QSettings> settings;
 QFutureWatcher<QVariantMap> startup;
 QThreadPool m_catalogParser;
 int m_catalogParses=0;
 int m_catalogParseJobs=0;
 int nextId=0;
};

#include <QGuiApplication>
#include <QDateTime>
#include <QIcon>
#include <QFile>
#include "runtime.h"
#include "dialogueaudio.h"
#include "mediacontroller.h"
#include "systemsample.h"
#include "eventtraceapp.h"
#include "gputimer.h"
#include "materialcoordinates.h"
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickWindow>
#include <QSGRendererInterface>
#include <QElapsedTimer>
#include <QJsonDocument>
#include <QJsonObject>
#include <QJsonArray>
#include <QJSValue>
#include <QTcpServer>
#include <QTcpSocket>
#include <QHostAddress>
#include <QKeyEvent>
#include <QUrlQuery>
#include <QMutex>
#include <QMutexLocker>
#include <QBuffer>
#include <QTimer>
#include <QThread>
#include <QImage>
#if QT_CONFIG(opengl)
#include <QOpenGLContext>
#include <QOpenGLFunctions>
#endif
#ifdef Q_OS_ANDROID
#include <QJniObject>
#include <QCoreApplication>
#endif
#include <algorithm>
#include <atomic>
#include <array>
#include <initializer_list>

// Development instrumentation in a separate package. Loopback by default; an
// explicit private-LAN peer intent enables a single-host TV acceptance session.
class Probe : public QObject {
 Q_OBJECT
public:
 QQuickWindow *window=nullptr;
 Runtime *runtime=nullptr;
 MediaController *media=nullptr;
 EventTraceApplication *eventTrace=nullptr;
 QElapsedTimer clock;
 ProbeDiagnostics::GpuTimer gpuTimer;
 quint64 renderFrameId=0;
 QMutex mutex;
 QVector<qint64> frames;
 QVector<qint64> guiTicks;
 QVector<double> frameCosts;
 QJsonArray frameSpans,motionFrames,motionStarts;
 QJsonObject graphicsInfo;
 std::atomic_bool tracePerformance{false},traceThreadCpu{false};
 qint64 frameStart=0,frameCpuStart=-1;
 Qt::HANDLE frameCpuThread=nullptr;
 std::array<qint64,4> phaseTimes{},phaseCpuTimes{};
 QTcpServer server;
 QHostAddress allowedPeer;
 QJsonArray inputEvents;
 quint64 inactiveTransitions=0;
 int pairedBackAfterRelease=0;
 QTimer keySequenceTimer;
 QList<int> sequenceKeys;
 int sequencePosted=0;
 quint64 sequenceRevision=0;
 void cancelKeySequence() { keySequenceTimer.stop();sequenceKeys.clear(); }
 bool startKeySequence(const QString &codes,int interval) {
  if(keySequenceTimer.isActive() || !sequenceKeys.isEmpty() || interval<40 || interval>1000)return false;
  const auto parts=codes.split(',');
  if(parts.isEmpty() || parts.size()>48)return false;
  QList<int> keys;
  for(const auto &part:parts) {
   bool ok=false;const int code=part.toInt(&ok);
   // Bounded directional replay only; confirmations/back remain explicit.
   if(!ok || (code!=Qt::Key_Left && code!=Qt::Key_Right && code!=Qt::Key_Up && code!=Qt::Key_Down))return false;
   keys.append(code);
  }
  sequenceKeys=keys;sequencePosted=0;++sequenceRevision;
  keySequenceTimer.start(interval);return true;
 }
 bool eventFilter(QObject *target,QEvent *event) override {
  if(event->type()==QEvent::KeyPress || event->type()==QEvent::KeyRelease) {
   const auto *key=static_cast<QKeyEvent *>(event);
   QJsonObject sample{{"key",key->key()},{"pressed",event->type()==QEvent::KeyPress},{"repeat",key->isAutoRepeat()},{"receiver",QString::fromLatin1(target->metaObject()->className())},{"at_ms",clock.nsecsElapsed()/1e6},{"on_window",target==window}};
   if(target==window && (key->key()==Qt::Key_Escape || key->key()==Qt::Key_Back))
    for(const auto *name:{"progress","opened","controlsVisible"})sample.insert(name,QJsonValue::fromVariant(window->property(name)));
   inputEvents.append(sample);
   if(inputEvents.size()>128)inputEvents.removeFirst();
   if(target==window && event->type()==QEvent::KeyRelease && pairedBackAfterRelease && key->key()==pairedBackAfterRelease) {
    const int code=pairedBackAfterRelease;pairedBackAfterRelease=0;
    // Start after the actual release, not before a possibly queued first key.
    QTimer::singleShot(170,window,[target=window,code] {
     QCoreApplication::postEvent(target,new QKeyEvent(QEvent::KeyPress,code,Qt::NoModifier));
     QCoreApplication::postEvent(target,new QKeyEvent(QEvent::KeyRelease,code,Qt::NoModifier));
    });
   }
  }
  return false;
 }
 Probe() { clock.start();gpuTimer.alignClock(clock);
  connect(&keySequenceTimer,&QTimer::timeout,this,[this] {
   if(!window || sequenceKeys.isEmpty()) { cancelKeySequence();return; }
   const int code=sequenceKeys.takeFirst();++sequencePosted;
   QCoreApplication::postEvent(window,new QKeyEvent(QEvent::KeyPress,code,Qt::NoModifier));
   QCoreApplication::postEvent(window,new QKeyEvent(QEvent::KeyRelease,code,Qt::NoModifier));
   if(sequenceKeys.isEmpty())keySequenceTimer.stop();
  });
  allowedPeer.setAddress(qEnvironmentVariable("HONGGUO_QT_PROBE_PEER"));
  connect(&server,&QTcpServer::newConnection,this,[this] {
   while(server.hasPendingConnections()) {
    auto *socket=server.nextPendingConnection();
    if(!allowedPeer.isNull() && socket->peerAddress()!=allowedPeer && !socket->peerAddress().isLoopback()){socket->abort();socket->deleteLater();continue;}
    connect(socket,&QTcpSocket::disconnected,socket,&QObject::deleteLater);
    connect(socket,&QTcpSocket::readyRead,this,[this,socket] {
     auto pending=socket->property("pending").toByteArray()+socket->readAll();
     if(!pending.contains("\r\n\r\n")){socket->setProperty("pending",pending);return;}
     const auto parts=pending.split(' ');
     if(parts.size()<2){socket->disconnectFromHost();return;}
     const QUrl url(QString::fromUtf8(parts[1])); const QUrlQuery query(url);
     const bool metrics=url.path()=="/metrics", system=url.path()=="/system", brief=metrics || system || query.queryItemValue("brief")=="true";
     bool keyPosted=false,sequenceAccepted=false;double keyPostedAt=-1;
     if(window && url.path()=="/keys") {
      if(query.queryItemValue("cancel")=="true")cancelKeySequence();
      else sequenceAccepted=startKeySequence(query.queryItemValue("codes",QUrl::FullyDecoded),query.queryItemValue("interval").toInt());
     }
     if(window && url.path()=="/key") {
      bool valid=false;const int code=query.queryItemValue("code").toInt(&valid);
      if(valid && (code==Qt::Key_Left || code==Qt::Key_Right || code==Qt::Key_Up || code==Qt::Key_Down || code==Qt::Key_Enter || code==Qt::Key_Return || code==Qt::Key_Escape || code==Qt::Key_Back || code==Qt::Key_Menu || code==Qt::Key_Space)) {
       keyPostedAt=clock.nsecsElapsed()/1e6;
       // A back pair avoids a network round trip consuming a live transition.
       const bool backPair=query.queryItemValue("back_pair")=="true" && (code==Qt::Key_Escape || code==Qt::Key_Back);
       const auto postKey=[target=window,code] {
        QCoreApplication::postEvent(target,new QKeyEvent(QEvent::KeyPress,code,Qt::NoModifier));
        QCoreApplication::postEvent(target,new QKeyEvent(QEvent::KeyRelease,code,Qt::NoModifier));
       };
       postKey();
       // Respect Navigation's repeat guard from the actual first release.
       if(backPair)pairedBackAfterRelease=code;
       keyPosted=true;
      }
     }
     if(window && url.path()=="/action") {
      if(query.queryItemValue("name")=="activate"){window->raise();window->requestActivate();}
      else QMetaObject::invokeMethod(window,"testAction",Q_ARG(QVariant,query.queryItemValue("name")),Q_ARG(QVariant,query.queryItemValue("value")));
     }
     if(window && url.path()=="/control") {
      if(query.hasQueryItem("traceThreadCpu"))traceThreadCpu=query.queryItemValue("traceThreadCpu")=="true";
      if(eventTrace && query.hasQueryItem("traceEvents"))eventTrace->enabled=query.queryItemValue("traceEvents")=="true";
      if(query.hasQueryItem("traceGpu")){gpuTimer.setEnabled(query.queryItemValue("traceGpu")=="true");window->update();}
      for(auto name:{"compactNavigationRegistry","opened","expanded","frosted","portrait","fromCard","controlsVisible","optimizeVideo","optimizeCards","cullCards","optimizeHiddenMaterials","asynchronousPages","incubateOverscan","asynchronousCatalog","compactRankOverscan","virtualCatalog","virtualCatalogGrid","lazyCatalogHeaders","resetCatalogScroll","pinGridLayers","reuseGridSlots","retainHeaderSchemas","retainCatalogHeaders","stageCatalogRoute","retainCatalogItems","directPoster","lazyChoices","retainChromeButtons","retainCorePages","freezeVideo","safeBackdropFade","refreshPausedBackdrop","phaseAlignedBackdrop","nativeCardVideo","linearBlurSampling","reusePanels","prewarmPanels","sharedSprings","tracePerformance"})
       if(query.hasQueryItem(name)) window->setProperty(name,query.queryItemValue(name)=="true");
      for(auto name:{"currentCard","focusRow","focusIndex","firstFrameTimeout","videoBackdropInterval","backdropMinGap","materialInterval"})
       if(query.hasQueryItem(name)) window->setProperty(name,query.queryItemValue(name).toInt());
     }
     if(window && url.path()=="/control" && query.hasQueryItem("testSeek"))
      QMetaObject::invokeMethod(window,"testAction",Q_ARG(QVariant,QStringLiteral("seek")),Q_ARG(QVariant,query.queryItemValue("testSeek")));
     if(url.path()=="/control" && query.hasQueryItem("tracePerformance")){tracePerformance=query.queryItemValue("tracePerformance")=="true";if(runtime)runtime->setMotionTrace(tracePerformance);}
     if(runtime && url.path()=="/control" && query.hasQueryItem("motionTrace"))runtime->setMotionTrace(tracePerformance && query.queryItemValue("motionTrace")=="true");
     if(window && url.path()=="/control" && query.hasQueryItem("visualProgress"))window->setProperty("visualProgress",query.queryItemValue("visualProgress").toDouble());
     if(url.path()=="/reset" && eventTrace)eventTrace->clearEvents();
     if(url.path()=="/reset"){gpuTimer.reset();if(window)window->update();}
     if(url.path()=="/reset") {QMutexLocker lock(&mutex);frames.clear();guiTicks.clear();frameCosts.clear();frameSpans=QJsonArray();motionFrames=QJsonArray();motionStarts=QJsonArray();if(runtime)runtime->clearMotionSteps();if(window)window->setProperty("videoGeometryChanges",0);}
     const auto collectStart=clock.nsecsElapsed();
     QJsonObject data=brief && !metrics ? QJsonObject{} : summary();
     if(system)data.insert("system",ProbeDiagnostics::systemSample());
     if(system && query.queryItemValue("cpuClockProbe")=="true") {
      QElapsedTimer cost;cost.start();qint64 last=-1;
      for(int i=0;i<128;++i)last=ProbeDiagnostics::threadCpuNanoseconds();
      const auto elapsed=cost.nsecsElapsed();
      data.insert("thread_clock_cost",QJsonObject{{"supported",last>=0},{"reads",128},{"total_ms",elapsed/1e6},{"mean_us",elapsed/128e3}});
     }
     if(system){QMutexLocker lock(&mutex);data.insert("graphics_info",graphicsInfo);}
     if(url.path()=="/key"){data.insert("key_posted",keyPosted);data.insert("key_posted_at_ms",keyPostedAt);}
     if(!brief || metrics)data.insert("input_events",inputEvents);
     if(!brief) {
       QVariant held;QMetaObject::invokeMethod(window,"heldLayerCount",Q_RETURN_ARG(QVariant,held));data.insert("catalog_held_layers",held.toInt());
#ifdef Q_OS_LINUX
     QFile memory(QStringLiteral("/proc/self/status"));
     if (memory.open(QIODevice::ReadOnly)) {
      const auto lines=memory.readAll().split('\n');
      for(const auto &line:lines) {
       if(line.startsWith("VmRSS:"))data.insert("resident_kib",line.simplified().split(' ').value(1).toLongLong());
       if(line.startsWith("VmHWM:"))data.insert("peak_resident_kib",line.simplified().split(' ').value(1).toLongLong());
      }
     }
#endif
     }
     if(url.path()=="/keys")data.insert("sequence_accepted",sequenceAccepted);
     data.insert("sequence_active",keySequenceTimer.isActive());
     data.insert("sequence_revision",qint64(sequenceRevision));
     data.insert("sequence_posted",sequencePosted);
     data.insert("motion_trace",runtime && runtime->motionTrace());
     data.insert("window_active",window && window->isActive());
     data.insert("inactive_transitions",qint64(inactiveTransitions));
     if(!brief) {
     data.insert("focus_object",QGuiApplication::focusObject()?QString::fromLatin1(QGuiApplication::focusObject()->metaObject()->className()):QString());
     data.insert("android_hardware",qEnvironmentVariable("HONGGUO_QT_HARDWARE"));
     data.insert("backend_reason",qEnvironmentVariable("HONGGUO_QT_BACKEND_REASON"));
     const auto api=window?window->rendererInterface()->graphicsApi():QSGRendererInterface::Unknown;
     data.insert("graphics_api",api==QSGRendererInterface::Vulkan?"Vulkan":api==QSGRendererInterface::OpenGL?"OpenGL":api==QSGRendererInterface::Metal?"Metal":"other");
     data.insert("text_renderer",QQuickWindow::textRenderType()==QQuickWindow::CurveTextRendering?"curve":"default");
     }
     if(window) {
      if(brief) {
       collectProperties(data,{"sharedSprings","sharedSpringScope","sharedSpringCount","sharedSpringTicking","animations","controlsVisible","ready","section","focusedId","focusedLayer","opened","progress","modalDepth","modalTitle","loading","mediaLoading","mediaError","playingId","decodedFrames","mediaGeneration","episode","itemCount","menuWarmComplete","keepAwake","catalogRenderedOffset","catalogResidents","catalogLayerPins","catalogCreates","catalogRemoves","catalogHeaderCreates","currentCard","chromeButtonsCreated","chromeButtonsRemoved","homeDelegatesCreated","homeDelegatesRemoved","panelCreates","panelReuses","videoBackdropCaptures","lastBackdropGeneration","lastBackdropFrame","backdropBlendInterruptions","backdropShortFades","materialCaptures","materialCompleted","videoBackdropCompleted","dynamicBackdropActive","safeBackdropFade","refreshPausedBackdrop","phaseAlignedBackdrop","backdropMinGap"});
       if(metrics)collectProperties(data,{"performanceEvents","mediaStatistics","panelTimings"});
      } else {
      collectProperties(data,{"sharedSprings","sharedSpringScope","sharedSpringCount","sharedSpringTicking","toastMessage","dialogueMix","dialogueActive","dialogueError","audioStatistics","mediaStatistics","animations","prewarmPanels","panelPrewarmed","menuWarmComplete","warmingMenu","reusePanels","panelCreates","panelReuses","panelTimings","linearBlurSampling","videoBackdropCaptures","lastBackdropGeneration","lastBackdropFrame","backdropBlendInterruptions","backdropShortFades","materialCaptures","materialCompleted","videoBackdropCompleted","dynamicBackdropActive","safeBackdropFade","refreshPausedBackdrop","phaseAlignedBackdrop","backdropMinGap","videoBackdropFade","videoBackdropInterval","materialInterval","previewAllowed","opened","expanded","frosted","portrait","currentCard","focusRow","focusIndex","testSeek","decodedFrames","mediaGeneration","chromeButtonsCreated","chromeButtonsRemoved","homeDelegatesCreated","homeDelegatesRemoved","catalogRenderedOffset","catalogResidents","catalogLayerPins","catalogColumns","catalogCreates","catalogRemoves","catalogHeaderCreates","registeredNavigationNodes","compactNavigationRegistry","tracePerformance","performanceEvents","videoDuration","playbackState","videoPosition","videoStatus","pendingSeek","videoSeekable","videoError","progress","controlsVisible","userPaused","keepAwake","fromCard","optimizeVideo","optimizeCards","cullCards","optimizeHiddenMaterials","asynchronousPages","incubateOverscan","asynchronousCatalog","compactRankOverscan","virtualCatalog","virtualCatalogGrid","lazyCatalogHeaders","resetCatalogScroll","pinGridLayers","reuseGridSlots","retainHeaderSchemas","retainCatalogHeaders","stageCatalogRoute","retainCatalogItems","directPoster","lazyChoices","retainChromeButtons","retainCorePages","freezeVideo","visualProgress","displayProgress","directVideo","nativeCardVideo","nativeVideoSampling","transitionMoving","backgroundCaptureActive","videoCompositePasses","videoGeometryChanges","sourceVideoWidth","sourceVideoHeight","videoLayerWidth","videoLayerHeight","videoTextureWidth","videoTextureHeight","activeCardCount","section","focusedId","focusedLayer","modalDepth","modalTitle","itemCount","loading","catalogError","mediaError","ready","tlsAvailable","focusTargets","playerControls","playbackRate","episode","mediaLoading","playingId","searchQuery","pageOffset","filtersExpanded"});
      data.insert("surface_width",window->width()*window->devicePixelRatio());
      data.insert("surface_height",window->height()*window->devicePixelRatio());
      data.insert("dpr",window->devicePixelRatio());
      if(url.path()=="/screenshot") {
       QBuffer buffer;buffer.open(QIODevice::WriteOnly);
       auto capture=window->grabWindow();
       if(query.queryItemValue("full")!="true")capture=capture.scaled(960,540,Qt::KeepAspectRatio,Qt::SmoothTransformation);
       capture.save(&buffer,"PNG");
       data.insert("png",QString::fromLatin1(buffer.data().toBase64()));
      }
     }
     }
     if(window && query.queryItemValue("materialMaps")=="true") {
      QJsonArray maps;
      for(auto *mapping:window->findChildren<MaterialCoordinates*>()) {
       auto *item=mapping->item(),*scene=mapping->scene();
       if(!item || !scene || !mapping->valid())continue;
       const auto point=[](const QPointF &p){return QJsonObject{{"x",p.x()},{"y",p.y()}};};
       const auto origin=item->mapToItem(scene,QPointF(0,0));
       QString scope;
       for(auto *ancestor=item;ancestor;ancestor=ancestor->parentItem()) {
        const auto value=ancestor->property("layerName");
        if(value.isValid()){scope=value.toString();break;}
       }
       maps.append(QJsonObject{{"id",item->property("navId").toString()},{"type",QString::fromLatin1(item->metaObject()->className())},
        {"scope",scope},{"sceneSize",point(QPointF(scene->width(),scene->height()))},{"itemSize",point(QPointF(item->width(),item->height()))},
        {"revision",qint64(mapping->revision())},{"origin",point(mapping->origin().toPointF())},
        {"xAxis",point(mapping->xAxis().toPointF())},{"yAxis",point(mapping->yAxis().toPointF())},
        {"expectedOrigin",point(origin)},{"expectedX",point(item->mapToItem(scene,QPointF(item->width(),0))-origin)},
        {"expectedY",point(item->mapToItem(scene,QPointF(0,item->height()))-origin)}});
      }
      data.insert("material_maps",maps);
     }
     if(window && query.queryItemValue("features")=="true"){
      collectProperties(data,{"featureState"});
      if(runtime)data.insert("catalog_parse_jobs",runtime->catalogParseJobs());
     }
     data.insert("thread_cpu_trace",traceThreadCpu.load());
     data.insert("event_trace",eventTrace && eventTrace->enabled.load());
     if(media)data.insert("media_statistics_reads",qint64(media->statisticsReadCount()));
     data.insert("probe_collect_ms",(clock.nsecsElapsed()-collectStart)/1e6);
     data.insert("snapshot_ms",clock.nsecsElapsed()/1e6);
     data.insert("snapshot_unix_ms",QDateTime::currentMSecsSinceEpoch());
     const auto serializeStart=clock.nsecsElapsed();
     const auto body=QJsonDocument(data).toJson(QJsonDocument::Compact);
     const auto serializeUs=(clock.nsecsElapsed()-serializeStart)/1000;
     socket->write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nX-Probe-Serialize-Us: "+QByteArray::number(serializeUs)+"\r\nContent-Length: "+QByteArray::number(body.size())+"\r\n\r\n"+body);
     socket->disconnectFromHost();
    });
   }
  });
  if(!server.listen(allowedPeer.isNull()?QHostAddress(QHostAddress::LocalHost):QHostAddress(QHostAddress::AnyIPv4),54213)) qFatal("Trial probe port unavailable");
 }
 void collectProperties(QJsonObject &data,std::initializer_list<const char*> names) {
  for(const auto *name:names) {
   QVariant value;
   if(QByteArray(name)=="mediaStatistics" && media )value=media->statistics();
   else if(QByteArray(name)=="focusTargets" || QByteArray(name)=="playerControls")
    QMetaObject::invokeMethod(window,QByteArray(name)=="focusTargets"?"snapshotFocusTargets":"snapshotPlayerControls",Q_RETURN_ARG(QVariant,value));
   else value=window->property(name);
   if(value.metaType()==QMetaType::fromType<QJSValue>())value=value.value<QJSValue>().toVariant();
   data.insert(name,QJsonValue::fromVariant(value));
  }
 }
 void recordGraphicsInfo() {
  QJsonObject info{{"opengl_context",false}};
#if QT_CONFIG(opengl)
  if(auto *context=QOpenGLContext::currentContext()) {
   auto *functions=context->functions();
   auto string=[functions](GLenum name){const auto *value=functions->glGetString(name);return value?QString::fromLatin1(reinterpret_cast<const char *>(value)):QString();};
   info=QJsonObject{{"opengl_context",true},{"is_gles",context->isOpenGLES()},
    {"vendor",string(GL_VENDOR)},{"renderer",string(GL_RENDERER)},{"version",string(GL_VERSION)},
    {"native_timer_query_ext",context->hasExtension(QByteArrayLiteral("GL_EXT_disjoint_timer_query"))}};
   // Capability inspection only. No query objects, GPU waits or timed commands.
   QElapsedTimer capabilityCost;capabilityCost.start();QJsonObject procedures;
   for(const auto *name:{"glGenQueriesEXT","glDeleteQueriesEXT","glBeginQueryEXT","glEndQueryEXT","glQueryCounterEXT","glGetQueryivEXT","glGetQueryObjectuivEXT","glGetQueryObjectui64vEXT"})
    procedures.insert(QString::fromLatin1(name),context->getProcAddress(name)!=nullptr);
   info.insert("timer_query_functions",procedures);
   if(info.value("native_timer_query_ext").toBool()) {
    using GetQueryivProc=void (QOPENGLF_APIENTRYP)(GLenum,GLenum,GLint*);
    const auto getQuery=reinterpret_cast<GetQueryivProc>(context->getProcAddress("glGetQueryivEXT"));
    GLint timestampBits=-1,elapsedBits=-1;
    if(getQuery) {getQuery(0x8E28,0x8864,&timestampBits);getQuery(0x88BF,0x8864,&elapsedBits);}
    info.insert("timer_timestamp_bits",timestampBits);info.insert("timer_elapsed_bits",elapsedBits);
   }
   info.insert("timer_capability_read_us",capabilityCost.nsecsElapsed()/1e3);
  }
#endif
  info.insert("render_thread_is_gui",QThread::currentThread()==thread());
  info.insert("requested_render_loop",qEnvironmentVariable("QSG_RENDER_LOOP"));
  QMutexLocker lock(&mutex);graphicsInfo=info;
 }
 static QJsonValue cpuMilliseconds(qint64 value) {return value<0?QJsonValue(QJsonValue::Null):QJsonValue(value/1e6);}
 void markPhase(size_t index) {
  if(tracePerformance) {
   phaseTimes[index]=clock.nsecsElapsed();
   phaseCpuTimes[index]=traceThreadCpu?ProbeDiagnostics::threadCpuNanoseconds():-1;
  }
 }
 void guiTick() {
  if(!tracePerformance)return;
  const auto at=clock.nsecsElapsed();const auto cpu=traceThreadCpu?ProbeDiagnostics::threadCpuNanoseconds():-1;const auto motion=runtime?runtime->takeMotionSteps():Runtime::MotionSample{};
  QMutexLocker lock(&mutex);guiTicks.append(at);if(guiTicks.size()>512)guiTicks.remove(0,128);
  QJsonObject row{{"at",at/1e6},{"dt_ms",motion.dt*1000},{"steps",motion.steps},{"fresh_steps",motion.fresh},{"first_wait_ms",motion.firstWait}};
  if(traceThreadCpu) {row.insert("cpu_at_ms",cpuMilliseconds(cpu));row.insert("cpu_on_gui",QThread::currentThread()==thread());}
  motionFrames.append(row);
  if(motionFrames.size()>512)motionFrames.removeFirst();
 }
 void swapped() {QMutexLocker lock(&mutex);frames.append(clock.nsecsElapsed());if(frames.size()>20000)frames.remove(0,5000);}
 void frameBegin() {
  ++renderFrameId;
  frameStart=clock.nsecsElapsed();phaseTimes.fill(0);phaseCpuTimes.fill(-1);
  frameCpuStart=tracePerformance && traceThreadCpu?ProbeDiagnostics::threadCpuNanoseconds():-1;
  frameCpuThread=frameCpuStart>=0?QThread::currentThreadId():nullptr;
 }
 void frameEnd() {
  if(!frameStart)return;
  const auto end=clock.nsecsElapsed();
  const auto cpuEnd=tracePerformance && traceThreadCpu?ProbeDiagnostics::threadCpuNanoseconds():-1;
  QMutexLocker lock(&mutex);frameCosts.append((end-frameStart)/1e6);
  if(tracePerformance) {
   QJsonObject row{{"frame_id",qint64(renderFrameId)},{"begin",frameStart/1e6},{"end",end/1e6},{"sync_begin",phaseTimes[0]/1e6},{"sync_end",phaseTimes[1]/1e6},{"render_begin",phaseTimes[2]/1e6},{"render_end",phaseTimes[3]/1e6}};
   if(traceThreadCpu) {
    row.insert("cpu_begin",cpuMilliseconds(frameCpuStart));row.insert("cpu_end",cpuMilliseconds(cpuEnd));
    row.insert("cpu_sync_begin",cpuMilliseconds(phaseCpuTimes[0]));row.insert("cpu_sync_end",cpuMilliseconds(phaseCpuTimes[1]));
    row.insert("cpu_render_begin",cpuMilliseconds(phaseCpuTimes[2]));row.insert("cpu_render_end",cpuMilliseconds(phaseCpuTimes[3]));
    row.insert("cpu_same_thread",frameCpuThread==QThread::currentThreadId());
    row.insert("cpu_on_gui",QThread::currentThread()==thread());
   }
   frameSpans.append(row);if(frameSpans.size()>512)frameSpans.removeFirst();
  }
  if(frameCosts.size()>20000)frameCosts.remove(0,5000);
 }

 QJsonObject summary() {
  QVector<qint64> copy,ticks;QVector<double> costs;QJsonArray spans,motions,starts;{QMutexLocker lock(&mutex);copy=frames;ticks=guiTicks;costs=frameCosts;spans=frameSpans;motions=motionFrames;starts=motionStarts;}
  QJsonArray guiTimes;for(auto t:ticks)guiTimes.append(t/1e6);
  QJsonArray times;QVector<double> gaps;for(auto t:copy)times.append(t/1e6);
  for(int i=1;i<copy.size();++i)gaps.append((copy[i]-copy[i-1])/1e6);
  std::sort(gaps.begin(),gaps.end());QJsonObject out{{"frame_swapped_ms",times},{"frame_spans_ms",spans},{"gui_ticks_ms",guiTimes},{"motion_frames_ms",motions},{"motion_starts",starts},{"frames",copy.size()}};
  out.insert("gpu_timer",gpuTimer.snapshot());
  if(eventTrace) {out.insert("slow_gui_events",eventTrace->snapshot());out.insert("gui_key_events",eventTrace->keySnapshot());}
  if(!gaps.empty()) {
   out.insert("swap_fps",(copy.size()-1)*1e9/(copy.last()-copy.first()));
   out.insert("swap_p95_ms",gaps[qRound((gaps.size()-1)*.95)]);
   out.insert("swap_max_ms",gaps.last());
  }
  if(!costs.empty()){std::sort(costs.begin(),costs.end());out.insert("cpu_frame_p95_ms",costs[qRound((costs.size()-1)*.95)]);out.insert("cpu_frame_max_ms",costs.last());}
  return out;
 }
};
int main(int argc,char **argv) {
 bool coreCheck=false;for(int i=1;i<argc;++i)if(QByteArray(argv[i])=="--check-core")coreCheck=true;
 if(coreCheck) {
  QCoreApplication app(argc,argv);app.setApplicationName("HongguoQtTrial");app.setApplicationVersion(QStringLiteral(HONGGUO_VERSION));
  Runtime runtime;
  QObject::connect(&runtime,&Runtime::startupChanged,&app,[&]{
   if(runtime.ready()) {qInfo().noquote()<<QJsonDocument(QJsonObject{{"ready",true},{"tls",runtime.tlsAvailable()},{"version",runtime.version()}}).toJson(QJsonDocument::Compact);app.exit(0);}
   else if(!runtime.startupError().isEmpty()){qCritical().noquote()<<runtime.startupError();app.exit(1);}
  });
  QTimer::singleShot(20000,&app,[&]{qCritical()<<"Core startup timed out";app.exit(2);});
  runtime.start();return app.exec();
 }

#ifdef Q_OS_ANDROID
 const QJniObject context(QNativeInterface::QAndroidApplication::context().object());
 const auto intent=context.callObjectMethod("getIntent","()Landroid/content/Intent;");
 QString mode;
#ifdef HONGGUO_ENABLE_PROBE
 mode=intent.callObjectMethod("getStringExtra","(Ljava/lang/String;)Ljava/lang/String;",QJniObject::fromString("trial_backend").object()).toString();
#endif
 if(mode=="basic")qputenv("QSG_RENDER_LOOP","basic");
 const auto hardware=QJniObject::getStaticObjectField("android/os/Build","HARDWARE","Ljava/lang/String;").toString();
 const bool emulator=hardware.contains("ranchu") || hardware.contains("goldfish");
 const bool vulkan=mode=="vulkan" || (mode.isEmpty() && emulator);
 qputenv("HONGGUO_QT_HARDWARE",hardware.toUtf8());
 qputenv("HONGGUO_QT_BACKEND_REASON",mode.isEmpty()?(emulator?"emulator-default":"physical-default"):"explicit");
 QQuickWindow::setGraphicsApi(vulkan?QSGRendererInterface::Vulkan:QSGRendererInterface::OpenGL);
#endif
 qputenv("QSG_INFO","1");
 if(!qEnvironmentVariableIsSet("QT_QUICK_CONTROLS_STYLE"))qputenv("QT_QUICK_CONTROLS_STYLE","Basic");
#if defined(Q_OS_ANDROID) && defined(HONGGUO_ENABLE_PROBE)
 // Same-package owner/GUI comparison is diagnostic-only and opt-in.
 const auto mediaThread=intent.callObjectMethod("getStringExtra","(Ljava/lang/String;)Ljava/lang/String;",QJniObject::fromString("trial_media_thread").object()).toString();
 if(mediaThread=="gui")qputenv("HONGGUO_QT_MEDIA_THREAD","0");
 else qunsetenv("HONGGUO_QT_MEDIA_THREAD");
 const auto fixture=intent.callObjectMethod("getStringExtra","(Ljava/lang/String;)Ljava/lang/String;",QJniObject::fromString("qt_service").object()).toString();
 if(!fixture.isEmpty())qputenv("HONGGUO_QT_SERVICE",fixture.toUtf8());
 const auto probePeer=intent.callObjectMethod("getStringExtra","(Ljava/lang/String;)Ljava/lang/String;",QJniObject::fromString("qt_probe_peer").object()).toString();
 const QHostAddress peer(probePeer); const auto ipv4=peer.toIPv4Address();
 if(peer.protocol()==QAbstractSocket::IPv4Protocol && ((ipv4&0xff000000)==0x0a000000 || (ipv4&0xffff0000)==0xc0a80000 || (ipv4&0xfff00000)==0xac100000))qputenv("HONGGUO_QT_PROBE_PEER",probePeer.toUtf8());
 else qunsetenv("HONGGUO_QT_PROBE_PEER");
 const bool benchmark=intent.callMethod<jboolean>("getBooleanExtra","(Ljava/lang/String;Z)Z",QJniObject::fromString("trial_benchmark").object(),false);
#elif defined(HONGGUO_ENABLE_PROBE)
 const bool benchmark=qEnvironmentVariableIsSet("HONGGUO_QT_BENCHMARK");
#else
 const bool benchmark=false;
#endif

 const bool backendFromEnvironment=qEnvironmentVariableIsSet("QT_MEDIA_BACKEND");
 if(!backendFromEnvironment)qputenv("QT_MEDIA_BACKEND","ffmpeg");
#ifdef HONGGUO_ENABLE_PROBE
 EventTraceApplication app(argc,argv);
#else
 QGuiApplication app(argc,argv);
#endif
 app.setApplicationName("HongguoQtTrial");
 app.setWindowIcon(QIcon(":/branding/ic_launcher.png"));
 app.setApplicationDisplayName(QStringLiteral(HONGGUO_APP_NAME));app.setApplicationVersion(QStringLiteral(HONGGUO_VERSION));
#ifdef Q_OS_ANDROID
 const auto manager=context.callObjectMethod("getPackageManager","()Landroid/content/pm/PackageManager;");
 const auto feature=QJniObject::fromString("android.software.leanback");
 const bool television=manager.callMethod<jboolean>("hasSystemFeature","(Ljava/lang/String;)Z",feature.object());
 context.callMethod<void>("setRequestedOrientation","(I)V",jint(television?6:-1));
#endif
 Runtime runtime;
#ifdef Q_OS_ANDROID
 if(!backendFromEnvironment && runtime.preference("mediaBackend",QStringLiteral("ffmpeg")).toString()=="android")qputenv("QT_MEDIA_BACKEND","android");
#endif
#ifdef Q_OS_ANDROID
 if(qEnvironmentVariable("QT_MEDIA_BACKEND")=="android") {
  // Android MediaPlayer frames are external GL textures, never VkImage handles.
  QQuickWindow::setGraphicsApi(QSGRendererInterface::OpenGL);
  qputenv("HONGGUO_QT_BACKEND_REASON","native-media-gl-interop");
 }
#endif
#ifdef Q_OS_ANDROID
 // The emulator's Vulkan path can alternately draw small glyphs black and
 // correctly colored, while its OpenGL path corrupts image textures. Keep
 // Vulkan there, but render glyph outlines without the distance-field atlas.
 bool curveText=emulator && QQuickWindow::graphicsApi()==QSGRendererInterface::Vulkan;
#ifdef HONGGUO_ENABLE_PROBE
 const auto textMode=intent.callObjectMethod("getStringExtra","(Ljava/lang/String;)Ljava/lang/String;",
  QJniObject::fromString("trial_text").object()).toString();
 if(textMode=="atlas")curveText=false;
#endif
 if(curveText)QQuickWindow::setTextRenderType(QQuickWindow::CurveTextRendering);
#endif
 MediaController mediaController;DialogueAudio dialogueAudio;QQmlApplicationEngine engine;

 if(runtime.preference("decodeMode",QStringLiteral("auto")).toString()=="software")qputenv("QT_FFMPEG_DECODING_HW_DEVICE_TYPES",QByteArray(""));
#ifdef HONGGUO_ENABLE_PROBE
 Probe probe;probe.runtime=&runtime;probe.media=&mediaController;probe.eventTrace=&app;app.alignClock(probe.clock);app.installEventFilter(&probe);
 QObject::connect(&runtime,&Runtime::motionFirstStep,&probe,[&](const QString &label,double wait,double dt){
  QMutexLocker lock(&probe.mutex);probe.motionStarts.append(QJsonObject{{"at",probe.clock.nsecsElapsed()/1e6},{"label",label},{"wait_ms",wait},{"dt_ms",dt*1000}});
  if(probe.motionStarts.size()>256)probe.motionStarts.removeFirst();
 },Qt::DirectConnection);
 engine.rootContext()->setContextProperty("trial",&probe);
#endif
 engine.rootContext()->setContextProperty("runtime",&runtime);
 engine.rootContext()->setContextProperty("dialogueAudio",&dialogueAudio);
 engine.rootContext()->setContextProperty("mediaController",&mediaController);
 engine.loadFromModule("HongguoTrial",benchmark?"Trial":"Main");
 if(engine.rootObjects().empty())return 1;
 auto *window=qobject_cast<QQuickWindow*>(engine.rootObjects().first());
 if(!window)return 2;
#ifdef HONGGUO_ENABLE_PROBE
 probe.window=window;
 QObject::connect(window,&QQuickWindow::afterRendering,&probe,&Probe::recordGraphicsInfo,Qt::ConnectionType(Qt::DirectConnection|Qt::SingleShotConnection));
 QObject::connect(window,&QQuickWindow::activeChanged,&probe,[&probe]{if(!probe.window->isActive())++probe.inactiveTransitions;});
 QObject::connect(probe.window,&QQuickWindow::afterAnimating,&probe,&Probe::guiTick,Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::beforeFrameBegin,&probe,&Probe::frameBegin,Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::afterFrameEnd,&probe,&Probe::frameEnd,Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::beforeSynchronizing,&probe,[&probe]{probe.markPhase(0);},Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::afterSynchronizing,&probe,[&probe]{probe.markPhase(1);},Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::beforeRendering,&probe,[&probe]{probe.markPhase(2);},Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::afterRendering,&probe,[&probe]{probe.markPhase(3);},Qt::DirectConnection);
 QObject::connect(probe.window,&QQuickWindow::frameSwapped,&probe,&Probe::swapped,Qt::DirectConnection);
 QObject::connect(window,&QQuickWindow::afterRendering,&probe,[&probe]{probe.gpuTimer.sample(probe.window,probe.renderFrameId);},Qt::DirectConnection);
 QObject::connect(window,&QQuickWindow::sceneGraphInvalidated,&probe,[&probe]{probe.gpuTimer.invalidate();},Qt::DirectConnection);
#endif
#ifdef Q_OS_ANDROID
 window->showFullScreen();
#endif
 return app.exec();
}
#include "main.moc"

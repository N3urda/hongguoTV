#pragma once
#include "gpuqueryring.h"
#include <QQuickWindow>
#include <QElapsedTimer>
#include <QJsonArray>
#include <QJsonObject>
#include <QMutex>
#include <QMutexLocker>
#include <QPointer>
#include <atomic>
#if QT_CONFIG(opengl)
#include <QOpenGLContext>
#include <QOpenGLFunctions>
#endif

namespace ProbeDiagnostics {
class NativeGpuDriver final : public GpuQueryDriver {
public:
 unsigned bits=0;
 QString api,reason;
 bool initialize() {
#if QT_CONFIG(opengl)
  auto *c=QOpenGLContext::currentContext();
  if(!c) {reason="no-current-opengl-context";return false;}
  owner=c;ext=c->isOpenGLES();
  if(ext && !c->hasExtension(QByteArrayLiteral("GL_EXT_disjoint_timer_query"))) {reason="missing-disjoint-timer-extension";return false;}
  api=ext?"gles-ext":"desktop-core";
  auto resolve=[c,this](const char *base){return c->getProcAddress(QByteArray(base)+(ext?"EXT":""));};
  gen=reinterpret_cast<Gen>(resolve("glGenQueries"));del=reinterpret_cast<Delete>(resolve("glDeleteQueries"));
  counter=reinterpret_cast<Counter>(resolve("glQueryCounter"));getQuery=reinterpret_cast<GetQuery>(resolve("glGetQueryiv"));
  get32=reinterpret_cast<Get32>(resolve("glGetQueryObjectuiv"));get64=reinterpret_cast<Get64>(resolve("glGetQueryObjectui64v"));
  if(!gen||!del||!counter||!getQuery||!get32||!get64) {reason="missing-timestamp-procedure";return false;}
  GLint n=0;getQuery(0x8E28,0x8864,&n);
  if(n<=0 || n>64) {reason="no-timestamp-counter-bits";return false;}
  bits=unsigned(n);return true;
#else
  reason="opengl-not-built";return false;
#endif
 }
 bool current() const {
#if QT_CONFIG(opengl)
  return owner && owner==QOpenGLContext::currentContext();
#else
  return false;
#endif
 }
 bool create(unsigned n,unsigned *ids) override {
#if QT_CONFIG(opengl)
  if(!current())return false;gen(GLsizei(n),ids);return true;
#else
  Q_UNUSED(n);Q_UNUSED(ids);return false;
#endif
 }
 void destroy(unsigned n,const unsigned *ids) override {
#if QT_CONFIG(opengl)
  if(current())del(GLsizei(n),ids);
#else
  Q_UNUSED(n);Q_UNUSED(ids);
#endif
 }
 void stamp(unsigned id) override {
#if QT_CONFIG(opengl)
  counter(id,0x8E28);
#else
  Q_UNUSED(id);
#endif
 }
 bool ready(unsigned id) override {
#if QT_CONFIG(opengl)
  GLuint value=0;get32(id,0x8867,&value);return value!=0;
#else
  Q_UNUSED(id);return false;
#endif
 }
 std::uint64_t result(unsigned id) override {
#if QT_CONFIG(opengl)
  quint64 value=0;get64(id,0x8866,&value);return value;
#else
  Q_UNUSED(id);return 0;
#endif
 }
 bool disjoint() override {
#if QT_CONFIG(opengl)
  if(ext) {GLint value=0;owner->functions()->glGetIntegerv(0x8FBB,&value);return value!=0;}
#endif
  return false;
 }
 void clear() {bits=0;api.clear();reason.clear();
#if QT_CONFIG(opengl)
  owner=nullptr;
#endif
 }
private:
#if QT_CONFIG(opengl)
 using Gen=void(QOPENGLF_APIENTRYP)(GLsizei,GLuint*);
 using Delete=void(QOPENGLF_APIENTRYP)(GLsizei,const GLuint*);
 using Counter=void(QOPENGLF_APIENTRYP)(GLuint,GLenum);
 using GetQuery=void(QOPENGLF_APIENTRYP)(GLenum,GLenum,GLint*);
 using Get32=void(QOPENGLF_APIENTRYP)(GLuint,GLenum,GLuint*);
 using Get64=void(QOPENGLF_APIENTRYP)(GLuint,GLenum,quint64*);
 Gen gen=nullptr;Delete del=nullptr;Counter counter=nullptr;GetQuery getQuery=nullptr;Get32 get32=nullptr;Get64 get64=nullptr;
 QPointer<QOpenGLContext> owner;
 bool ext=false;
#endif
};

// Opt-in diagnostics only. Call sample after Qt has recorded the complete scene;
// beginExternalCommands drains its deferred GL buffer inside the timestamp pair.
class GpuTimer {
public:
 void alignClock(const QElapsedTimer &reference) {clock=reference;}
 void setEnabled(bool enabled) {wanted=enabled;}
 void reset() {QMutexLocker lock(&mutex);++revision;rows=QJsonArray();state=QJsonObject{};}
 QJsonObject snapshot() const {QMutexLocker lock(&mutex);auto out=state;if(out.isEmpty())out.insert("status",wanted.load()?"pending":"disabled");out.insert("requested",wanted.load());out.insert("reset_epoch",qint64(revision.load()));out.insert("samples",rows);return out;}
 void invalidate() {if(driver.current())ring.release();else ring.abandon();driver.clear();attempted=false;}
 void sample(QQuickWindow *window,std::uint64_t frame) {
  const bool enabled=wanted.load();
  const auto requestedRevision=revision.load();
  const bool resetPending=appliedRevision!=requestedRevision;
  if(resetPending) {ring.reset();appliedRevision=requestedRevision;}
  if(!enabled) {
   const bool changed=attempted || resetPending;
   if(attempted)invalidate();
   if(changed)publish("disabled",{},appliedRevision);
   return;
  }
  if(!attempted) {
   attempted=true;
   if(!driver.initialize() || !ring.initialize(driver.bits)) {publish("unsupported",{},appliedRevision);return;}
  }
  if(!ring.allocated()) {if(resetPending)publish("unsupported",{},appliedRevision);return;}
  if(!driver.current()) {ring.abandon();driver.reason="context-changed";publish("unsupported",{},appliedRevision);return;}
  const auto now=[this]{return clock.nsecsElapsed();};
  auto completed=ring.poll(frame,now);
  ring.measure(frame,now,[window]{window->beginExternalCommands();},[window]{window->endExternalCommands();});
  publish("active",completed,appliedRevision);
 }
private:
 void publish(const char *status,const GpuQueryRing::Batch &batch,quint64 epoch) {
  QMutexLocker lock(&mutex);
  if(epoch!=revision.load())return;
  state=QJsonObject{{"status",QString::fromLatin1(status)},{"backend",driver.api},{"reason",driver.reason},
   {"allocated",ring.allocated()},{"counter_bits",int(driver.bits)},{"capacity",int(GpuQueryRing::Capacity)},{"pending",int(ring.pending())},
   {"submitted",qint64(ring.stats.submitted)},{"completed",qint64(ring.stats.completed)},
   {"pool_full",qint64(ring.stats.full)},{"disjoint_events",qint64(ring.stats.disjoints)},
   {"discarded",qint64(ring.stats.discarded)},{"invalid",qint64(ring.stats.invalid)},
   {"scope","recorded-scene-submission"}};
  for(unsigned i=0;i<batch.count;++i) {
   const auto &s=batch.rows[i];
   rows.append(QJsonObject{{"frame_id",qint64(s.frame)},{"query_epoch",qint64(s.epoch)},
    {"resolved_frame_id",qint64(s.resolvedFrame)},{"latency_frames",qint64(s.resolvedFrame-s.frame)},
    {"gpu_elapsed_ms",s.elapsed/1e6},{"gpu_begin_ns",QString::number(qulonglong(s.begin))},{"gpu_end_ns",QString::number(qulonglong(s.end))},
    {"cpu_begin_ms",s.cpuBegin/1e6},{"cpu_end_ms",s.cpuEnd/1e6},
    {"cpu_drain_ms",(s.cpuDrainEnd-s.cpuDrainBegin)/1e6}});
   if(rows.size()>512)rows.removeFirst();
  }
 }
 NativeGpuDriver driver;
 GpuQueryRing ring{driver};
 QElapsedTimer clock;
 std::atomic_bool wanted{false};
 std::atomic<quint64> revision{0};
 quint64 appliedRevision=0;
 bool attempted=false;
 mutable QMutex mutex;
 QJsonArray rows;
 QJsonObject state;
};
}

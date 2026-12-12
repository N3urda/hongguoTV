#pragma once
#include <QGuiApplication>
#include <QEvent>
#include <QKeyEvent>
#include <QElapsedTimer>
#include <QJsonArray>
#include <QJsonObject>
#include <QThread>
#include <atomic>
#include "systemsample.h"

// Only instantiated in probe builds. No clocks or identity copies when off.
class EventTraceApplication final : public QGuiApplication {
public:
 EventTraceApplication(int &argc,char **argv):QGuiApplication(argc,argv) { clock.start(); }
 std::atomic_bool enabled{false};
 void alignClock(const QElapsedTimer &reference) { offset=reference.nsecsElapsed()/1e6-clock.nsecsElapsed()/1e6; }
 void clearEvents() { events=QJsonArray();keyEvents=QJsonArray(); }
 QJsonArray snapshot() const { return events; }
 QJsonArray keySnapshot() const { return keyEvents; }
protected:
 bool notify(QObject *receiver,QEvent *event) override {
  if(!enabled || !receiver || !event || QThread::currentThread()!=thread())
   return QGuiApplication::notify(receiver,event);
  // An event can delete its receiver. Copy identifiers before dispatch.
  const int type=int(event->type()),depth=nesting++;
  const bool windowKey=type==QEvent::KeyPress && receiver->isWindowType();
  const int key=windowKey?static_cast<QKeyEvent*>(event)->key():0;
  const auto name=QString::fromLatin1(receiver->metaObject()->className());
  const auto parent=receiver->parent()?QString::fromLatin1(receiver->parent()->metaObject()->className()):QString();
  const auto begin=clock.nsecsElapsed(),cpuBegin=ProbeDiagnostics::threadCpuNanoseconds();
  const bool result=QGuiApplication::notify(receiver,event);
  const auto end=clock.nsecsElapsed(),cpuEnd=ProbeDiagnostics::threadCpuNanoseconds();
  --nesting;
  if(windowKey) {
   keyEvents.append(QJsonObject{{"key",key},{"begin",begin/1e6+offset},{"end",end/1e6+offset},
    {"cpu_ms",cpuBegin>=0 && cpuEnd>=cpuBegin?QJsonValue((cpuEnd-cpuBegin)/1e6):QJsonValue(QJsonValue::Null)}});
   if(keyEvents.size()>128)keyEvents.removeFirst();
  }
  if(end-begin>=8000000) {
   events.append(QJsonObject{{"begin",begin/1e6+offset},{"end",end/1e6+offset},
    {"cpu_ms",cpuBegin>=0 && cpuEnd>=cpuBegin?QJsonValue((cpuEnd-cpuBegin)/1e6):QJsonValue(QJsonValue::Null)},
    {"receiver",name},{"parent",parent},{"type",type},{"depth",depth}});
   if(events.size()>256)events.removeFirst();
  }
  return result;
 }
private:
 QElapsedTimer clock;
 QJsonArray events,keyEvents;
 double offset=0;
 int nesting=0;
};

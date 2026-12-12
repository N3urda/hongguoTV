#pragma once
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonObject>
#ifdef Q_OS_LINUX
#include <unistd.h>
#include <time.h>
#endif

namespace ProbeDiagnostics {

inline qint64 threadCpuNanoseconds() {
#ifdef Q_OS_LINUX
 timespec value{};
 if(clock_gettime(CLOCK_THREAD_CPUTIME_ID,&value)==0)return qint64(value.tv_sec)*1000000000LL+value.tv_nsec;
#endif
 return -1;
}

// Explicit development snapshots only; no polling or I/O on the frame path.
inline QJsonValue sampleText(const QString &path) {
 QFile file(path);
 if(!file.open(QIODevice::ReadOnly))return QJsonValue::Null;
 return QString::fromUtf8(file.read(131072)).trimmed();
}
inline QJsonObject sampleFields(const QString &path,const QStringList &keys) {
 QJsonObject out;
 for(const auto &line:sampleText(path).toString().split('\n')) {
  const auto colon=line.indexOf(':');
  if(colon>0 && keys.contains(line.left(colon)))out.insert(line.left(colon),line.mid(colon+1).trimmed());
 }
 return out;
}
inline QJsonObject systemSample() {
 QJsonObject out;
#ifdef Q_OS_LINUX
 out.insert("supported",true);
 out.insert("clock_ticks_per_second",qint64(sysconf(_SC_CLK_TCK)));
 out.insert("process_stat",sampleText(QStringLiteral("/proc/self/stat")));
 out.insert("process",sampleFields(QStringLiteral("/proc/self/status"),{
  "VmRSS","VmHWM","VmSwap","RssAnon","RssFile","RssShmem","Threads",
  "voluntary_ctxt_switches","nonvoluntary_ctxt_switches"}));
 out.insert("memory",sampleFields(QStringLiteral("/proc/meminfo"),{
  "MemTotal","MemAvailable","MemFree","Cached","SwapTotal","SwapFree"}));
 out.insert("rollup",sampleFields(QStringLiteral("/proc/self/smaps_rollup"),{
  "Rss","Pss","Private_Clean","Private_Dirty","Shared_Clean","Shared_Dirty","Anonymous","Swap"}));
 QJsonArray cpus;
 const QDir cpuRoot(QStringLiteral("/sys/devices/system/cpu"));
 for(const auto &name:cpuRoot.entryList({"cpu*"},QDir::Dirs|QDir::NoDotAndDotDot)) {
  bool valid=false;const int index=name.mid(3).toInt(&valid);
  if(!valid || index<0 || index>=64)continue;
  const auto root=cpuRoot.filePath(name+"/cpufreq/");
  cpus.append(QJsonObject{{"cpu",index},{"current_raw",sampleText(root+"scaling_cur_freq")},
   {"maximum_raw",sampleText(root+"cpuinfo_max_freq")},{"limit_raw",sampleText(root+"scaling_max_freq")}});
 }
 out.insert("cpu_frequency",cpus);
 QJsonArray temperatures;
 const QDir thermal(QStringLiteral("/sys/class/thermal"));
 for(const auto &name:thermal.entryList({"thermal_zone*"},QDir::Dirs|QDir::NoDotAndDotDot)) {
  if(temperatures.size()>=32)break;
  const auto root=thermal.filePath(name+'/');
  temperatures.append(QJsonObject{{"zone",name},{"type",sampleText(root+"type")},{"temperature_raw",sampleText(root+"temp")}});
 }
 out.insert("thermal",temperatures);
#else
 out.insert("supported",false);
#endif
 return out;
}

} // namespace ProbeDiagnostics

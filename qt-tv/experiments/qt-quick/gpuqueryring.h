#pragma once
#include <array>
#include <cstdint>
#include <limits>

namespace ProbeDiagnostics {
// Render-thread-only protocol. Results are never read until both markers are ready.
struct GpuQueryDriver {
 virtual ~GpuQueryDriver() = default;
 virtual bool create(unsigned count, unsigned *ids) = 0;
 virtual void destroy(unsigned count, const unsigned *ids) = 0;
 virtual void stamp(unsigned id) = 0;
 virtual bool ready(unsigned id) = 0;
 virtual std::uint64_t result(unsigned id) = 0;
 virtual bool disjoint() = 0;
};
class GpuQueryRing {
public:
 static constexpr unsigned Capacity=16;
 struct Sample {
  std::uint64_t frame=0,epoch=0,resolvedFrame=0,begin=0,end=0,elapsed=0;
  std::int64_t cpuBegin=0,cpuEnd=0,cpuDrainBegin=0,cpuDrainEnd=0;
 };
 struct Stats {
  std::uint64_t submitted=0,completed=0,full=0,disjoints=0,discarded=0,invalid=0;
 } stats;
 struct Batch { std::array<Sample,Capacity> rows{};unsigned count=0; };
 explicit GpuQueryRing(GpuQueryDriver &driver):driver(driver) {}
 bool initialize(unsigned counterBits) {
  if(initialized)return bits==counterBits;
  if(!counterBits || counterBits>64)return false;
  std::array<unsigned,Capacity*2> ids{};
  if(!driver.create(unsigned(ids.size()),ids.data())) {
   driver.destroy(unsigned(ids.size()),ids.data());return false;
  }
  for(unsigned id:ids)if(!id) { driver.destroy(unsigned(ids.size()),ids.data());return false; }
  for(unsigned i=0;i<Capacity;++i) {entries[i].a=ids[i*2];entries[i].b=ids[i*2+1];}
  bits=counterBits;initialized=true;return true;
 }
 void release() {
  if(initialized) {
   std::array<unsigned,Capacity*2> ids{};
   for(unsigned i=0;i<Capacity;++i) {ids[i*2]=entries[i].a;ids[i*2+1]=entries[i].b;}
   driver.destroy(unsigned(ids.size()),ids.data());
  }
  abandon();
 }
 // A destroyed/lost GL context owns deletion of its namespace. Never delete its
 // numeric names in a different current context.
 void abandon() {stats.discarded+=pending();initialized=false;entries={};next=0;++epoch;}
 void reset() {for(auto &s:entries)s.pending=false;next=0;stats={};++epoch;}
 unsigned pending() const {unsigned n=0;for(const auto &s:entries)n+=s.pending;return n;}
 bool allocated() const {return initialized;}
 template<class Now> Batch poll(std::uint64_t frame,Now now) {
  Batch batch;
  if(!initialized)return batch;
  if(driver.disjoint()) {invalidate();return batch;}
  for(auto &s:entries) {
   if(!s.pending || !driver.ready(s.a) || !driver.ready(s.b))continue;
   auto row=s.sample;row.begin=driver.result(s.a);row.end=driver.result(s.b);
   const auto mask=bits==64?std::numeric_limits<std::uint64_t>::max():(std::uint64_t(1)<<bits)-1;
   row.begin&=mask;row.end&=mask;row.elapsed=(row.end-row.begin)&mask;
   row.resolvedFrame=frame;s.pending=false;
   const auto elapsedCpu=now()-row.cpuBegin;
   // An elapsed GPU interval cannot exceed the time from CPU issue to result
   // availability. Keep bad/zero data out of performance conclusions, count it.
   if(!row.elapsed || elapsedCpu<0 || row.elapsed>std::uint64_t(elapsedCpu)+1000000) {++stats.invalid;continue;}
   batch.rows[batch.count++]=row;
  }
  // A clock discontinuity can occur during polling, too.
  if(driver.disjoint()) {stats.discarded+=batch.count;invalidate();batch.count=0;return batch;}
  stats.completed+=batch.count;return batch;
 }
 template<class Now,class Drain,class Restore>
 bool measure(std::uint64_t frame,Now now,Drain drain,Restore restore) {
  if(!initialized)return false;
  unsigned index=Capacity;
  for(unsigned i=0;i<Capacity;++i)if(!entries[(next+i)%Capacity].pending) {index=(next+i)%Capacity;break;}
  if(index==Capacity) {++stats.full;return false;}
  auto &s=entries[index];next=(index+1)%Capacity;
  s.sample={};s.sample.frame=frame;s.sample.epoch=epoch;s.sample.cpuBegin=now();
  driver.stamp(s.a);
  s.sample.cpuDrainBegin=now();drain();s.sample.cpuDrainEnd=now();
  driver.stamp(s.b);restore();s.sample.cpuEnd=now();
  s.pending=true;++stats.submitted;return true;
 }
private:
 struct Slot {unsigned a=0,b=0;bool pending=false;Sample sample;};
 void invalidate() {++stats.disjoints;stats.discarded+=pending();for(auto &s:entries)s.pending=false;++epoch;}
 GpuQueryDriver &driver;
 std::array<Slot,Capacity> entries{};
 unsigned bits=0,next=0;
 bool initialized=false;
 std::uint64_t epoch=0;
};
}

#include "../../gpuqueryring.h"
#include <cassert>
#include <map>
#include <vector>
#include <iostream>
using namespace ProbeDiagnostics;
struct Driver:GpuQueryDriver {
 struct Query {bool available=false;std::uint64_t value=0;};
 std::map<unsigned,Query> queries;
 unsigned creates=0,deletes=0,reads=0,stamps=0,disjointCalls=0,disjointAt=0;
 bool partial=false;
 bool create(unsigned n,unsigned *ids) override {++creates;for(unsigned i=0;i<n;++i)ids[i]=partial&&i==n-1?0:i+1;return true;}
 void destroy(unsigned n,const unsigned*) override {deletes+=n;}
 void stamp(unsigned id) override {++stamps;queries[id]={false,stamps*1000ULL};}
 bool ready(unsigned id) override {return queries.at(id).available;}
 std::uint64_t result(unsigned id) override {assert(ready(id));++reads;return queries.at(id).value;}
 bool disjoint() override {return ++disjointCalls==disjointAt;}
 void readyAll() {for(auto &q:queries)q.second.available=true;}
};
int main() {
 std::int64_t clock=1000000;auto now=[&]{return clock;};int drains=0,restores=0;
 auto issue=[&](GpuQueryRing &r,unsigned frame){return r.measure(frame,now,[&]{++drains;clock+=10000;},[&]{++restores;});};
 {
  Driver d;GpuQueryRing r(d);assert(r.initialize(64));assert(issue(r,1));
  assert(r.poll(2,now).count==0&&d.reads==0);
  d.queries[1].available=true;assert(r.poll(3,now).count==0&&d.reads==0);
  d.readyAll();auto b=r.poll(4,now);assert(b.count==1&&b.rows[0].frame==1&&b.rows[0].resolvedFrame==4&&b.rows[0].elapsed==1000);
  assert(r.poll(5,now).count==0&&d.reads==2);
  for(unsigned i=0;i<r.Capacity;++i)assert(issue(r,6+i));
  int before=drains;assert(!issue(r,30)&&drains==before&&r.stats.full==1&&r.pending()==16);
  r.reset();assert(r.pending()==0&&r.stats.submitted==0);d.readyAll();assert(r.poll(31,now).count==0);
  assert(issue(r,32));r.abandon();assert(d.deletes==0&&!r.allocated()&&r.stats.discarded==1);
 }
 for(unsigned when:{1U,2U}) {
  Driver d;GpuQueryRing r(d);assert(r.initialize(64));assert(issue(r,1));d.readyAll();d.disjointAt=when;
  assert(r.poll(2,now).count==0&&r.stats.completed==0&&r.stats.disjoints==1&&r.stats.discarded==1&&r.pending()==0);
  assert(d.reads==(when==1?0:2));
 }
 for(unsigned bits:{32U,64U}) {
  Driver d;GpuQueryRing r(d);assert(r.initialize(bits));assert(issue(r,1));d.readyAll();
  d.queries[1].value=bits==64?UINT64_MAX-499:UINT32_MAX-499;d.queries[2].value=500;
  auto b=r.poll(2,now);assert(b.count==1&&b.rows[0].elapsed==1000);
  assert(issue(r,3));d.readyAll();d.queries[3].value=100;d.queries[4].value=100;
  assert(r.poll(4,now).count==0&&r.stats.invalid==1);
  assert(issue(r,5));d.readyAll();d.queries[5].value=100;d.queries[6].value=1000000000;
  assert(r.poll(6,now).count==0&&r.stats.invalid==2);
  r.release();r.release();assert(d.deletes==32);
 }
 {
  Driver d;d.partial=true;GpuQueryRing r(d);assert(!r.initialize(64)&&!r.allocated()&&d.deletes==32);
  assert(!r.initialize(0)&&!r.initialize(65)&&d.creates==1);
 }
 assert(drains==restores);std::cout<<"GPU query protocol: failure/lifecycle checks passed\n";
}

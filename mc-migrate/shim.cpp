// Minimal C ABI over Mojang-format LevelDB (raw-deflate id 4, zlib id 2).
#include <string>
#include <cstring>
#include <cstdlib>
#include "leveldb/db.h"
#include "leveldb/write_batch.h"
#include "leveldb/zlib_compressor.h"
#include "leveldb/filter_policy.h"
#include "leveldb/cache.h"
using namespace leveldb;
struct H { DB* db; ZlibCompressorRaw raw; ZlibCompressor zl; const FilterPolicy* fp; Options o; };
static char* dup(const std::string& s){ char* p=(char*)malloc(s.size()+1); memcpy(p,s.data(),s.size()); return p; }
extern "C" {
void* mc_open(const char* path, char** err){
  H* h=new H{nullptr,ZlibCompressorRaw(-1),ZlibCompressor(-1),NewBloomFilterPolicy(10),Options()};
  h->o.filter_policy=h->fp; h->o.create_if_missing=false; h->o.paranoid_checks=true;
  h->o.compressors[0]=&h->raw; h->o.compressors[1]=&h->zl; h->o.write_buffer_size=4*1024*1024;
  Status s=DB::Open(h->o,path,&h->db);
  if(!s.ok()){ *err=dup(s.ToString()+std::string(1,'\0')); delete h->fp; delete h; return nullptr; }
  return h;
}
void mc_close(void* p){ H* h=(H*)p; delete h->db; delete h->fp; delete h; }
void* mc_iter(void* p){ ReadOptions r; r.verify_checksums=true; r.fill_cache=false;
  Iterator* it=((H*)p)->db->NewIterator(r); it->SeekToFirst(); return it; }
int mc_iter_next(void* q,const char** k,size_t* kl,const char** v,size_t* vl){
  Iterator* it=(Iterator*)q; static thread_local std::string ks,vs;
  if(!it->Valid()) return it->status().ok()?0:-1;
  ks=it->key().ToString(); vs=it->value().ToString();
  *k=ks.data(); *kl=ks.size(); *v=vs.data(); *vl=vs.size(); it->Next(); return 1; }
void mc_iter_free(void* q){ delete (Iterator*)q; }
void* mc_batch(){ return new WriteBatch(); }
void mc_batch_put(void* b,const char* k,size_t kl,const char* v,size_t vl){ ((WriteBatch*)b)->Put(Slice(k,kl),Slice(v,vl)); }
int mc_write(void* p,void* b,char** err){ WriteOptions w; w.sync=true;
  Status s=((H*)p)->db->Write(w,(WriteBatch*)b); delete (WriteBatch*)b;
  if(!s.ok()){ *err=dup(s.ToString()+std::string(1,'\0')); return -1; } return 0; }
void mc_free(void* p){ free(p); }
}

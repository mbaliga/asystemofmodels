/* skiko_order_driver.c: the load-order smoke of ERRATA ERR-ENG-15. Mirrors the desktop app's process: Compose (Skiko) is loaded FIRST,
 * the engine libraries are loaded afterwards by absolute path in loadOrder, then a model is loaded. Skiko's libskiko-linux-arm64.so
 * statically links and exports an old libstdc++ with GNU-unique std::locale::id objects; without ASOM_CXX_ISOLATE the system
 * libstdc++ merges onto them and llama_model::print_info SIGSEGVs on linux-aarch64.
 *
 *   skiko_order_driver <engine dir> <model.gguf> [libskiko.so]      prints PASS lines and exits 0, or dies by signal (CRASH).
 */
#include <stdio.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
static void *L(const char*dir,const char*n){char p[1024];snprintf(p,sizeof p,"%s/%s",dir,n);void*h=dlopen(p,RTLD_LAZY);if(!h){printf("dlopen %s: %s\n",p,dlerror());exit(3);}return h;}
int main(int argc,char**argv){
  if (argc>3) { void*s=dlopen(argv[3],RTLD_LAZY); printf("skiko dlopen=%p %s\n",s,s?"":dlerror()); fflush(stdout); if(!s){printf("FAIL: skiko could not be loaded, the smoke would prove nothing\n");return 4;} }
  L(argv[1],"libggml-base.so");L(argv[1],"libggml.so");L(argv[1],"libllama.so");void*e=L(argv[1],"libasom_engine.so");
  int(*lb)(const char*)=dlsym(e,"asom_load_backends");
  void*(*ld)(const char*,int,int,int,char*,size_t)=dlsym(e,"asom_load");
  char err[512]={0};
  printf("backends=%d\n",lb(argv[1]));fflush(stdout);
  void*h=ld(argv[2],2048,2,0,err,sizeof err);
  printf("load=%p err=%s\n",h,err);
  if(h) printf("PASS: model loaded after skiko\n");
  return h?0:1;
}

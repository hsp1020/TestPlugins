// QuickSRNet Small W8A8 inference using system NNAPI or Qualcomm HTP.
// The packed graph uses official learned weights and per-channel encodings.
// No CPU/GPU fallback is permitted for the neural inference.
#include <android/NeuralNetworks.h>
#include <android/log.h>
#include <jni.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <dlfcn.h>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include <thread>
#include <mutex>
#include <condition_variable>
#include <functional>
#include <exception>
#include <utility>
#include <fstream>
#include "quicksrnet_qnn.h"
#include "quicksrnet_pixels.h"

namespace {
constexpr unsigned BASE_TILE=512, LARGE_TILE=648, M=4;
// NNAPI retains its original packed, fixed-shape model. Only QNN may choose LARGE_TILE.
constexpr unsigned T=BASE_TILE;
using Clock=std::chrono::steady_clock;
double elapsed(Clock::time_point t) { return std::chrono::duration<double,std::milli>(Clock::now()-t).count(); }
void check(int code,const char* stage) {
    if(code!=ANEURALNETWORKS_NO_ERROR) throw std::runtime_error(std::string(stage)+" code="+std::to_string(code));
}
// Dedicated same-frame CPU worker. A task never survives native process().
// Exceptions are handed back to the inference thread before its buffers expire.
class CandidateWorker {
    std::mutex mutex;
    std::condition_variable cv;
    std::function<void()> task;
    std::exception_ptr error;
    bool busy=false,stopping=false;
    std::thread thread;
    void loop(){
        std::unique_lock<std::mutex> lock(mutex);
        for(;;){
            cv.wait(lock,[&]{return task||stopping;});
            if(stopping&&!task)return;
            auto work=std::move(task);task={};lock.unlock();std::exception_ptr failure;
            try{work();}catch(...){failure=std::current_exception();}
            lock.lock();error=failure;busy=false;cv.notify_all();
        }
    }
public:
    CandidateWorker():thread([this]{loop();}){}
    ~CandidateWorker(){
        {std::unique_lock<std::mutex> lock(mutex);cv.wait(lock,[&]{return !busy;});stopping=true;}
        cv.notify_all();thread.join();
    }
    void submit(std::function<void()> work){
        {std::lock_guard<std::mutex> lock(mutex);if(busy||error)throw std::runtime_error("Pipeline worker unavailable");
         task=std::move(work);busy=true;}
        cv.notify_all();
    }
    void wait(){
        std::exception_ptr failure;
        {std::unique_lock<std::mutex> lock(mutex);cv.wait(lock,[&]{return !busy;});failure=std::exchange(error,nullptr);}
        if(failure)std::rethrow_exception(failure);
    }
};
struct Session {
    std::vector<uint8_t> weights;
    ANeuralNetworksModel* model=nullptr;
    ANeuralNetworksCompilation* compilation=nullptr;
    std::vector<uint8_t> input;
    std::vector<uint8_t> output;
    double tileMs=0;
    uint32_t frames=0;
    unsigned tile=BASE_TILE;
    unsigned candidate=0,tileHeight=0,batch=1;
    std::string profileFile;
    std::unique_ptr<CandidateWorker> worker;
    std::unique_ptr<QnnImageSession> qnn;
    ~Session(){ worker.reset(); if(compilation)ANeuralNetworksCompilation_free(compilation); if(model)ANeuralNetworksModel_free(model); }
    std::vector<uint8_t>& inputBytes(){return qnn?qnn->inputBytes():input;}
    const std::vector<uint8_t>& outputBytes() const{return qnn?qnn->outputBytes():output;}
    void run(){
        if(qnn){qnn->run();return;}
        ANeuralNetworksExecution* e=nullptr;
        check(ANeuralNetworksExecution_create(compilation,&e),"execution");
        std::unique_ptr<ANeuralNetworksExecution,decltype(&ANeuralNetworksExecution_free)> guard(e,ANeuralNetworksExecution_free);
        check(ANeuralNetworksExecution_setInput(e,0,nullptr,input.data(),input.size()),"input");
        check(ANeuralNetworksExecution_setOutput(e,0,nullptr,output.data(),output.size()),"output");
        check(ANeuralNetworksExecution_compute(e),"compute");
    }
};
struct Reader {
    const std::vector<uint8_t>& bytes; size_t p=0;
    const uint8_t* take(size_t n){ if(n>bytes.size()-p)throw std::runtime_error("Truncated weights"); auto q=bytes.data()+p;p+=n;return q;}
    uint32_t u(){uint32_t v;std::memcpy(&v,take(4),4);return v;}
    std::vector<uint32_t> vec(uint32_t n){if(n>1024)throw std::runtime_error("Graph count");std::vector<uint32_t> v;v.reserve(n);while(n--)v.push_back(u());return v;}
};
// Diagnose normal loader access only; never invoke a vendor RPC or change its namespace.
void probeQualcommTransport() {
    const char* paths[]={"libcdsprpc.so","/vendor/lib64/libcdsprpc.so"};
    for(const char* path:paths){
        (void)dlerror();
        void* handle=dlopen(path,RTLD_NOW|RTLD_LOCAL);
        if(!handle){
            const char* error=dlerror();
            __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_TRANSPORT_LOAD path=%s success=false error=%s",path,error?error:"unknown");
            continue;
        }
        (void)dlerror();
        const bool rpcSymbol=dlsym(handle,"remote_handle64_open")!=nullptr;
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_TRANSPORT_LOAD path=%s success=true remote_handle64_open=%d",path,rpcSymbol?1:0);
        dlclose(handle);
        return;
    }
}
void build(Session& s) {
    s.input.resize(T*T*3);s.output.resize(T*T*12);
    Reader r{s.weights};
    if(std::memcmp(r.take(4),"QSR8",4)!=0||r.u()!=1||r.u()!=T||r.u()!=4)
        throw std::runtime_error("Invalid QuickSRNet model");
    constexpr uint32_t operations=4;
    constexpr float pixelScale=1.f/255.f;
    check(ANeuralNetworksModel_create(&s.model),"model");
    uint32_t next=0;
    auto operand=[&](int32_t type,std::vector<uint32_t> dims,float scale=0.f) {
        ANeuralNetworksOperandType d{};
        d.type=type;d.dimensionCount=dims.size();d.dimensions=dims.empty()?nullptr:dims.data();d.scale=scale;d.zeroPoint=0;
        check(ANeuralNetworksModel_addOperand(s.model,&d),"operand");
        return next++;
    };
    auto constant=[&](uint32_t id,const void* data,size_t bytes) {
        check(ANeuralNetworksModel_setOperandValue(s.model,id,data,bytes),"constant");
    };
    const uint32_t input=operand(ANEURALNETWORKS_TENSOR_QUANT8_ASYMM,{1,T,T,3},pixelScale);
    uint32_t previous=input;
    const uint32_t padding=operand(ANEURALNETWORKS_INT32,{}),stride=operand(ANEURALNETWORKS_INT32,{}),fuse=operand(ANEURALNETWORKS_INT32,{});
    const int32_t same=ANEURALNETWORKS_PADDING_SAME,one=1,none=ANEURALNETWORKS_FUSED_NONE;
    constant(padding,&same,4);constant(stride,&one,4);constant(fuse,&none,4);
    for(uint32_t layer=0;layer<operations;++layer){
        const uint32_t ic=r.u(),oc=r.u();
        if(ic!=(layer==0?3u:32u)||oc!=(layer==3?12u:32u))throw std::runtime_error("QuickSRNet layer shape");
        std::vector<float> scales(oc);
        std::memcpy(scales.data(),r.take(oc*4),oc*4);
        if(!std::all_of(scales.begin(),scales.end(),[](float v){return std::isfinite(v)&&v>0.f;}))
            throw std::runtime_error("QuickSRNet weight scale");
        const auto weights=operand(ANEURALNETWORKS_TENSOR_QUANT8_SYMM_PER_CHANNEL,{oc,3,3,ic});
        const ANeuralNetworksSymmPerChannelQuantParams quant{0,oc,scales.data()};
        check(ANeuralNetworksModel_setOperandSymmPerChannelQuantParams(s.model,weights,&quant),"weight scales");
        constant(weights,r.take(size_t(oc)*ic*9),size_t(oc)*ic*9);
        const auto bias=operand(ANEURALNETWORKS_TENSOR_INT32,{oc});
        constant(bias,r.take(oc*4),oc*4);
        const auto output=operand(ANEURALNETWORKS_TENSOR_QUANT8_ASYMM,{1,T,T,oc},pixelScale);
        const uint32_t args[]={previous,weights,bias,padding,stride,stride,fuse};
        check(ANeuralNetworksModel_addOperation(s.model,ANEURALNETWORKS_CONV_2D,7,args,1,&output),"conv");
        previous=output; // Saturating uint8 output is exactly the model's ReLU1 range.
    }
    if(r.p!=s.weights.size())throw std::runtime_error("Trailing model data");
    check(ANeuralNetworksModel_identifyInputsAndOutputs(s.model,1,&input,1,&previous),"io");
    check(ANeuralNetworksModel_finish(s.model),"finish");
    uint32_t n=0;
    const int countCode=ANeuralNetworks_getDeviceCount(&n);
    __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","DEVICE_COUNT count=%u code=%d",n,countCode);
    if(countCode!=ANEURALNETWORKS_NO_ERROR){probeQualcommTransport();check(countCode,"devices");}
    const ANeuralNetworksDevice* selected=nullptr;
    for(uint32_t i=0;i<n;i++){
        ANeuralNetworksDevice* d=nullptr; int32_t type=0; const char* name=nullptr; const char* version=nullptr;
        int64_t featureLevel=0;
        const int deviceCode=ANeuralNetworks_getDevice(i,&d);
        if(deviceCode!=ANEURALNETWORKS_NO_ERROR||!d){
            __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","DEVICE_QUERY_ERROR index=%u stage=getDevice code=%d",i,deviceCode);
            continue;
        }
        const int typeCode=ANeuralNetworksDevice_getType(d,&type);
        const int nameCode=ANeuralNetworksDevice_getName(d,&name);
        const int versionCode=ANeuralNetworksDevice_getVersion(d,&version);
        const int featureCode=ANeuralNetworksDevice_getFeatureLevel(d,&featureLevel);
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","DEVICE index=%u name=%s type=%d version=%s feature=%lld typeCode=%d nameCode=%d versionCode=%d featureCode=%d",
            i,name?name:"?",type,version?version:"?",static_cast<long long>(featureLevel),typeCode,nameCode,versionCode,featureCode);
        if(typeCode!=ANEURALNETWORKS_NO_ERROR||type!=ANEURALNETWORKS_DEVICE_ACCELERATOR||selected)continue;
        const ANeuralNetworksDevice* candidate=d;
        std::unique_ptr<bool[]> supported(new bool[operations]{});
        const int supportCode=ANeuralNetworksModel_getSupportedOperationsForDevices(s.model,&candidate,1,supported.get());
        if(supportCode!=ANEURALNETWORKS_NO_ERROR){
            __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","DEVICE_SUPPORT_ERROR index=%u name=%s code=%d",i,name?name:"?",supportCode);
            continue;
        }
        unsigned count=0;for(unsigned j=0;j<operations;j++)count+=supported[j]?1:0;
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","DEVICE_SUPPORT name=%s supported=%u total=%u",name?name:"?",count,operations);
        if(count==operations)selected=d;
    }
    if(!selected){
        probeQualcommTransport();
        throw std::runtime_error("No accelerator supports entire QuickSRNet graph");
    }
    check(ANeuralNetworksCompilation_createForDevices(s.model,&selected,1,&s.compilation),"compile");
    check(ANeuralNetworksCompilation_setPreference(s.compilation,ANEURALNETWORKS_PREFER_SUSTAINED_SPEED),"preference");
    const auto start=Clock::now();
    check(ANeuralNetworksCompilation_finish(s.compilation),"compile_finish");
    const auto compileMs=elapsed(start);
    for(size_t i=0;i<s.input.size();++i)s.input[i]=static_cast<uint8_t>(i*131u+i/251u);
    s.run(); // Warm up separately from the steady-state timings.
    double sum=0;
    for(int i=0;i<3;i++){auto t=Clock::now();s.run();sum+=elapsed(t);}
    s.tileMs=sum/3;
    const char* name=nullptr;ANeuralNetworksDevice_getName(selected,&name);
    __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","NPU_READY device=%s compileMs=%.1f tileMs=%.2f tile=%u",name?name:"?",compileMs,s.tileMs,T);
}
unsigned tilesCandidate(int w,int h,unsigned tw,unsigned th){
    const unsigned cw=tw-2*M,ch=th-2*M;
    return ((w+cw-1)/cw)*((h+ch-1)/ch);
}
struct CandidateTile{int x0,y0,x1,y1,sx,sy,cols,rows;};
std::vector<CandidateTile> candidateTiles(int w,int h,unsigned tw,unsigned th){
    std::vector<CandidateTile> list;
    const int cw=int(tw)-2*M,ch=int(th)-2*M;
    for(int y0=0;y0<h;y0+=ch)for(int x0=0;x0<w;x0+=cw){
        const int sx=std::clamp(x0-int(M),0,std::max(0,w-int(tw)));
        const int sy=std::clamp(y0-int(M),0,std::max(0,h-int(th)));
        list.push_back({x0,y0,std::min(w,x0+cw),std::min(h,y0+ch),sx,sy,
                        std::min(int(tw),w-sx),std::min(int(th),h-sy)});
    }
    return list;
}
int candidateProcess(Session& s,const uint8_t* src,uint8_t* dst,int w,int h,bool planarOutput){
    const unsigned tw=s.tile,th=s.tileHeight;
    const size_t plane=size_t(tw)*th,framePlane=size_t(w)*h;
    const auto start=Clock::now();const auto frame=++s.frames;
    double packMs=0,runMs=0,unpackMs=0,waitMs=0;
    unsigned ran=0,completed=0;
    const unsigned count=tilesCandidate(w,h,tw,th);
    const bool trace=frame<=3||frame%60==0;
    auto report=[&](int code,const char* stage){
        if(trace||code)__android_log_print(code?ANDROID_LOG_WARN:ANDROID_LOG_INFO,"ElevateQuickSRNet",
         "FRAME_TIMING frame=%u code=%d stage=%s tiles=%u/%u tile=%u ran=%u packMs=%.2f npuMs=%.2f unpackMs=%.2f totalMs=%.2f variant=%u tileHeight=%u batch=%u waitMs=%.2f",
         frame,code,stage,completed,count,tw,ran,packMs,runMs,unpackMs,elapsed(start),s.candidate,th,s.batch,waitMs);
        return code;
    };
    // Rectangle and large-square inputs retain their true picture edges, never
    // crop them out into new zero-padded areas. Batch always has six real tiles.
    if((tw==LARGE_TILE&&(w<int(LARGE_TILE)||h<int(LARGE_TILE)))||
       (s.batch>1&&count!=s.batch)||planarOutput!=(s.candidate==9))
        return report(-1,"candidate_geometry");
    try{
        const auto list=candidateTiles(w,h,tw,th);
        auto pack=[&](const CandidateTile& t,uint8_t* input){
            auto begun=Clock::now();
            if(w<int(tw)||h<int(th))std::fill(input,input+plane*3,uint8_t(0));
            for(int y=0;y<t.rows;++y){
                const auto* row=src+(size_t(h-1-(t.sy+y))*w+t.sx)*4;
                quicksrnet_pixels::packRow(row,input,size_t(y)*tw,plane,t.cols,true);
            }
            packMs+=elapsed(begun);
        };
        auto unpack=[&](const CandidateTile& t,const uint8_t* output){
            auto begun=Clock::now();
            if(planarOutput){
                for(unsigned c=0;c<12;++c)for(int y=t.y0;y<t.y1;++y){
                    auto* target=dst+c*framePlane+size_t(h-1-y)*w+t.x0;
                    const auto* line=output+c*plane+size_t(y-t.sy)*tw+t.x0-t.sx;
                    std::memcpy(target,line,size_t(t.x1-t.x0));
                }
            }else{
                for(int y=t.y0;y<t.y1;++y){
                    auto* top=dst+(size_t(2*h-1-2*y)*2*w+2*t.x0)*4;
                    auto* bottom=top-size_t(2*w)*4;
                    const size_t pixel=size_t(y-t.sy)*tw+t.x0-t.sx;
                    if(s.candidate==5)quicksrnet_pixels::unpackRowWide(output,top,bottom,pixel,plane,t.x1-t.x0);
                    else quicksrnet_pixels::unpackRow(output,top,bottom,pixel,plane,t.x1-t.x0,true);
                }
            }
            unpackMs+=elapsed(begun);++completed;
        };
        auto infer=[&](unsigned slot){
            const auto at=Clock::now();s.qnn->run(slot);runMs+=elapsed(at);++ran;
        };
        if(s.batch>1){
            for(size_t i=0;i<list.size();++i)pack(list[i],s.qnn->candidateInput()+i*plane*3);
            infer(0);
            for(size_t i=0;i<list.size();++i)unpack(list[i],s.qnn->candidateOutput()+i*plane*12);
        }else if(s.candidate==6){
            // Double buffer: main runs one QNN tile; CPU worker unpacks the
            // completed tile, then packs the following tile in the freed slot.
            pack(list.front(),s.qnn->candidateInput(0));
            try{
                if(list.size()>1)s.worker->submit([&]{pack(list[1],s.qnn->candidateInput(1));});
                for(size_t i=0;i<list.size();++i){
                    const unsigned slot=i%2;
                    infer(slot);
                    auto wait=Clock::now();s.worker->wait();waitMs+=elapsed(wait);
                    // After the above join the CPU worker no longer holds this
                    // slot. The next inference uses the other slot exclusively.
                    s.worker->submit([&,i,slot]{
                        unpack(list[i],s.qnn->candidateOutput(slot));
                        if(i+2<list.size())pack(list[i+2],s.qnn->candidateInput(slot));
                    });
                }
                auto wait=Clock::now();s.worker->wait();waitMs+=elapsed(wait);
            }catch(...){
                // Drain even if inference or unpack fails; never return with
                // worker access to caller-owned source/destination or stack.
                try{s.worker->wait();}catch(...){}
                throw;
            }
        }else{
            for(const auto& t:list){pack(t,s.qnn->candidateInput());infer(0);unpack(t,s.qnn->candidateOutput());}
        }
        return report(0,"complete");
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_CANDIDATE_ERROR variant=%u %s",s.candidate,e.what());
        return report(-3,"candidate_exception");
    }
}
unsigned tiles(int w,int h,unsigned tile){const unsigned core=tile-2*M;return ((w+core-1)/core)*((h+core-1)/core);}
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_create(JNIEnv* env,jobject,jbyteArray data){
    try{
        auto s=std::make_unique<Session>();
        const auto n=env->GetArrayLength(data);
        if(n<32||n>4*1024*1024)throw std::runtime_error("Weight size");
        s->weights.resize(n);env->GetByteArrayRegion(data,0,n,reinterpret_cast<jbyte*>(s->weights.data()));
        if(env->ExceptionCheck())return 0;
        build(*s);return reinterpret_cast<jlong>(s.release());
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","NATIVE_INIT_ERROR %s",e.what());
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;
    }
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_createQnn(JNIEnv* env,jobject,jbyteArray data,jstring path,jint arch,jint tile){
    try{
        if(!data||!path||(arch!=69&&arch!=73&&arch!=75&&arch!=79&&arch!=81&&arch!=85))throw std::runtime_error("QNN unsupported HTP architecture");
        auto s=std::make_unique<Session>();
        const auto n=env->GetArrayLength(data);
        if(n<32||n>4*1024*1024)throw std::runtime_error("QNN model size");
        std::vector<uint8_t> model(n);
        env->GetByteArrayRegion(data,0,n,reinterpret_cast<jbyte*>(model.data()));
        if(env->ExceptionCheck())return 0;
        const char* chars=env->GetStringUTFChars(path,nullptr);
        if(!chars)return 0;
        const std::string dir(chars);
        env->ReleaseStringUTFChars(path,chars);
        if(tile!=int(BASE_TILE)&&tile!=int(LARGE_TILE))throw std::runtime_error("QNN tile unsupported");
        s->tile=static_cast<unsigned>(tile);
        s->qnn=std::make_unique<QnnImageSession>(s->tile);
        const auto init=Clock::now();
        s->qnn->initialize(dir,static_cast<unsigned>(arch),s->tile,model);
        const double compileMs=elapsed(init);
        auto& warm=s->inputBytes();
        for(size_t i=0;i<warm.size();++i)warm[i]=static_cast<uint8_t>(i*131u+i/251u);
        s->run();
        double sum=0;
        for(int i=0;i<3;i++){auto t=Clock::now();s->run();sum+=elapsed(t);}
        s->tileMs=sum/3;
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","NPU_READY device=QNN_HTP arch=%d compileMs=%.1f tileMs=%.2f tile=%u",arch,compileMs,s->tileMs,s->tile);
        return reinterpret_cast<jlong>(s.release());
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_INIT_ERROR %s",e.what());
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;
    }
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_createQnnCandidate(JNIEnv* env,jobject,jbyteArray data,jstring path,
                                                           jint arch,jint tileWidth,jint tileHeight,jint variant,jstring profilePath){
    try{
        if(!data||!path||(arch!=69&&arch!=73&&arch!=75&&arch!=79&&arch!=81&&arch!=85))throw std::runtime_error("QNN unsupported HTP architecture");
        const bool square=(tileWidth==int(BASE_TILE)||tileWidth==int(LARGE_TILE))&&tileWidth==tileHeight;
        if(variant<1||variant>9||
           (variant==1?!(tileWidth==648&&tileHeight==548):!square)||
           (variant==3&&tileWidth!=648))throw std::runtime_error("QNN candidate tile/variant unsupported");
#if !defined(__aarch64__)
        if(variant==5)throw std::runtime_error("NEON16 requires ARM64");
#endif
        auto s=std::make_unique<Session>();s->tile=tileWidth;s->tileHeight=tileHeight;s->candidate=variant;s->batch=variant==3?6:1;
        const auto n=env->GetArrayLength(data);
        if(n<32||n>4*1024*1024)throw std::runtime_error("QNN model size");
        std::vector<uint8_t> model(n);env->GetByteArrayRegion(data,0,n,reinterpret_cast<jbyte*>(model.data()));
        if(env->ExceptionCheck())return 0;
        const char* chars=env->GetStringUTFChars(path,nullptr);if(!chars)return 0;
        const std::string dir(chars);env->ReleaseStringUTFChars(path,chars);
        std::string profile;
        if(profilePath){const char* c=env->GetStringUTFChars(profilePath,nullptr);if(!c)return 0;profile.assign(c);env->ReleaseStringUTFChars(profilePath,c);}
        if(variant==8)s->profileFile=profile;
        s->qnn=std::make_unique<QnnImageSession>(s->tile,s->tileHeight,s->batch,s->candidate);
        const auto init=Clock::now();s->qnn->initialize(dir,arch,s->tile,model,profile);
        const double compileMs=elapsed(init);
        auto* warm=s->qnn->candidateInput();
        for(size_t i=0;i<s->qnn->candidateInputSize();++i)warm[i]=static_cast<uint8_t>(i*131u+i/251u);
        s->qnn->run();double sum=0.;
        for(int i=0;i<3;++i){const auto t=Clock::now();s->qnn->run();sum+=elapsed(t);}
        s->tileMs=sum/3;
        if(variant==6){
            // Validate the second slot's actual binding on HTP before starting.
            auto* next=s->qnn->candidateInput(1);
            std::copy(warm,warm+s->qnn->candidateInputSize(),next);
            s->qnn->run(1);
            if(std::memcmp(s->qnn->candidateOutput(),s->qnn->candidateOutput(1),size_t(s->tile)*s->tileHeight*12)!=0)
                throw std::runtime_error("QNN pipeline second slot output mismatch");
            s->worker=std::make_unique<CandidateWorker>();
        }
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet",
            "NPU_READY device=QNN_HTP arch=%d compileMs=%.1f tileMs=%.2f tile=%u tileHeight=%u batch=%u variant=%u",
            arch,compileMs,s->tileMs,s->tile,s->tileHeight,s->batch,s->candidate);
        return reinterpret_cast<jlong>(s.release());
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_CANDIDATE_INIT_ERROR variant=%d %s",variant,e.what());
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;
    }
}
extern "C" JNIEXPORT jdouble JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_estimateMs(JNIEnv*,jobject,jlong handle,jint w,jint h){
    auto s=reinterpret_cast<Session*>(handle);
    if(!s||w<=0||h<=0||int64_t(w)*h>std::numeric_limits<int32_t>::max()/16)return 1e9;
    if(s->candidate){
        const unsigned count=tilesCandidate(w,h,s->tile,s->tileHeight);
        const unsigned runs=s->batch>1?(count==s->batch?1:0):count;
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","ESTIMATE size=%dx%d tiles=%u tile=%u tileMs=%.2f margin=%u variant=%u tileHeight=%u batch=%u runs=%u",w,h,count,s->tile,s->tileMs,M,s->candidate,s->tileHeight,s->batch,runs);
        return runs?s->tileMs*runs:1e9;
    }
    const unsigned count=tiles(w,h,s->tile);
    __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","ESTIMATE size=%dx%d tiles=%u tile=%u tileMs=%.2f margin=%u",w,h,count,s->tile,s->tileMs,M);
    return s->tileMs*count;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_process(JNIEnv* env,jobject,jlong handle,jobject srcBuf,jobject dstBuf,jint w,jint h){
    auto s=reinterpret_cast<Session*>(handle);
    auto src=static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuf));
    auto dst=static_cast<uint8_t*>(env->GetDirectBufferAddress(dstBuf));
    if(!s||!src||!dst||w<1||h<1)return -1;
    const int64_t pixels=int64_t(w)*h;
    if(pixels>std::numeric_limits<int32_t>::max()/16||
       env->GetDirectBufferCapacity(srcBuf)<pixels*4||
       env->GetDirectBufferCapacity(dstBuf)<pixels*16)return -1;
    if(s->candidate)return candidateProcess(*s,src,dst,w,h,false);
    const unsigned tile=s->tile,core=tile-2*M;
    // 648 is only selected for source dimensions >=648. This avoids changing native
    // convolution boundary behavior when the smaller baseline sees a true edge.
    if(tile==LARGE_TILE&&(w<int(tile)||h<int(tile)))return -1;
    const auto start=Clock::now();
    const uint32_t frame=++s->frames;
    double packMs=0,runMs=0,unpackMs=0;
    unsigned ran=0,completed=0;
    const bool trace=frame<=3||frame%60==0;
    auto report=[&](int code,const char* stage){
        if(trace||code!=0)__android_log_print(code?ANDROID_LOG_WARN:ANDROID_LOG_INFO,"ElevateQuickSRNet",
            "FRAME_TIMING frame=%u code=%d stage=%s tiles=%u/%u tile=%u ran=%u packMs=%.2f npuMs=%.2f unpackMs=%.2f totalMs=%.2f",
            frame,code,stage,completed,tiles(w,h,tile),tile,ran,packMs,runMs,unpackMs,elapsed(start));
        return code;
    };
    try{
        auto& pixelsIn=s->inputBytes();
        const auto& pixelsOut=s->outputBytes();
        const bool planar=bool(s->qnn);
        const size_t plane=size_t(tile)*tile;
        for(int y0=0;y0<h;y0+=core)for(int x0=0;x0<w;x0+=core){
            const int sx=std::clamp(x0-int(M),0,std::max(0,w-int(tile)));
            const int sy=std::clamp(y0-int(M),0,std::max(0,h-int(tile)));
            const int columns=std::min(int(tile),w-sx),rows=std::min(int(tile),h-sy);
            const auto packStart=Clock::now();
            if(w<int(tile)||h<int(tile))std::fill(pixelsIn.begin(),pixelsIn.end(),uint8_t(0));
            for(int y=0;y<rows;++y){
                const auto* rgba=src+(size_t(h-1-(sy+y))*w+sx)*4;
                quicksrnet_pixels::packRow(rgba,pixelsIn.data(),size_t(y)*tile,plane,columns,planar);
            }
            const double tilePack=elapsed(packStart);packMs+=tilePack;
            const auto runStart=Clock::now();
            s->run();++ran;
            const double tileRun=elapsed(runStart);runMs+=tileRun;
            const auto unpackStart=Clock::now();
            const int x1=std::min(w,x0+int(core)),y1=std::min(h,y0+int(core));
            for(int y=y0;y<y1;++y){
                auto* top=dst+(size_t(2*h-1-2*y)*2*w+2*x0)*4;
                auto* bottom=top-size_t(2*w)*4;
                quicksrnet_pixels::unpackRow(pixelsOut.data(),top,bottom,
                    size_t(y-sy)*tile+x0-sx,plane,x1-x0,planar);
            }
            const double tileUnpack=elapsed(unpackStart);unpackMs+=tileUnpack;++completed;
            if(frame==1)__android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet",
                "TILE_TIMING index=%u/%u tile=%u packMs=%.2f npuMs=%.2f unpackMs=%.2f",completed,tiles(w,h,tile),tile,tilePack,tileRun,tileUnpack);
        }
        return report(0,"complete");
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","INFERENCE_ERROR %s",e.what());return report(-3,"exception");
    }
}
extern "C" JNIEXPORT jint JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_processPacked(JNIEnv* env,jobject,jlong handle,jobject srcBuf,jobject dstBuf,jint w,jint h){
    auto s=reinterpret_cast<Session*>(handle);
    auto src=static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuf));
    auto dst=static_cast<uint8_t*>(env->GetDirectBufferAddress(dstBuf));
    const int64_t pixels=int64_t(w)*h;
    if(!s||s->candidate!=9||!src||!dst||w<1||h<1||pixels>std::numeric_limits<int32_t>::max()/16||
       env->GetDirectBufferCapacity(srcBuf)<pixels*4||env->GetDirectBufferCapacity(dstBuf)<pixels*12)return -1;
    return candidateProcess(*s,src,dst,w,h,true);
}
extern "C" JNIEXPORT void JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_destroy(JNIEnv*,jobject,jlong handle){
    auto* s=reinterpret_cast<Session*>(handle);
    if(!s)return;
    const auto path=s->profileFile;
    delete s; // QNN session and provider close before the CSV is inspected/exported.
    if(!path.empty()){
        std::ifstream f(path,std::ios::binary|std::ios::ate);
        if(!f||f.tellg()<=0){__android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_PROFILE_UNAVAILABLE empty_or_missing=true");return;}
        const auto bytes=static_cast<long long>(f.tellg());f.seekg(0);
        size_t lines=0;std::string line;while(std::getline(f,line))++lines;
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_PROFILE_COMPLETE variant=8 bytes=%lld lines=%zu",bytes,lines);
    }
}

// LiveActionV1 SPAN inference using the Android system NNAPI.
// The packed graph contains the original author's fused convolution weights.
// No CPU/GPU fallback is permitted for the neural inference.
#include <android/NeuralNetworks.h>
#include <android/log.h>
#include <jni.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include "span_qnn.h"

namespace {
constexpr unsigned T=256, M=24, CORE=T-2*M;
using Clock=std::chrono::steady_clock;
double elapsed(Clock::time_point t) { return std::chrono::duration<double,std::milli>(Clock::now()-t).count(); }
void check(int code,const char* stage) {
    if(code!=ANEURALNETWORKS_NO_ERROR) throw std::runtime_error(std::string(stage)+" code="+std::to_string(code));
}
struct Session {
    std::vector<uint8_t> weights;
    ANeuralNetworksModel* model=nullptr;
    ANeuralNetworksCompilation* compilation=nullptr;
    std::vector<float> input=std::vector<float>(T*T*3);
    std::vector<float> output=std::vector<float>(T*T*12);
    double tileMs=0;
    std::unique_ptr<QnnSpanSession> qnn;
    ~Session(){ if(compilation)ANeuralNetworksCompilation_free(compilation); if(model)ANeuralNetworksModel_free(model); }
    void run(){
        if(qnn){qnn->run(input,output);return;}
        ANeuralNetworksExecution* e=nullptr;
        check(ANeuralNetworksExecution_create(compilation,&e),"execution");
        std::unique_ptr<ANeuralNetworksExecution,decltype(&ANeuralNetworksExecution_free)> guard(e,ANeuralNetworksExecution_free);
        // API 30+ supports a best-effort execution deadline; keep API 29 linkage clean.
        using TimeoutFn = int (*)(ANeuralNetworksExecution*, uint64_t);
        static auto timeout = reinterpret_cast<TimeoutFn>(dlsym(RTLD_DEFAULT,"ANeuralNetworksExecution_setTimeout"));
        if(timeout) (void)timeout(e,40'000'000ULL);
        check(ANeuralNetworksExecution_setInput(e,0,nullptr,input.data(),input.size()*sizeof(float)),"input");
        check(ANeuralNetworksExecution_setOutput(e,0,nullptr,output.data(),output.size()*sizeof(float)),"output");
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
            __android_log_print(ANDROID_LOG_WARN,"ElevateSPAN","QNN_TRANSPORT_LOAD path=%s success=false error=%s",path,error?error:"unknown");
            continue;
        }
        (void)dlerror();
        const bool rpcSymbol=dlsym(handle,"remote_handle64_open")!=nullptr;
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","QNN_TRANSPORT_LOAD path=%s success=true remote_handle64_open=%d",path,rpcSymbol?1:0);
        dlclose(handle);
        return;
    }
}
void build(Session& s) {
    Reader r{s.weights};
    if(std::memcmp(r.take(4),"SPAN",4)!=0||r.u()!=1||r.u()!=T) throw std::runtime_error("Invalid SPAN model");
    uint32_t operands=r.u(), operations=r.u(), input=r.u(), output=r.u();
    if(operands>1024||operations>1024||!operations||input>=operands||output>=operands)throw std::runtime_error("Graph limits");
    check(ANeuralNetworksModel_create(&s.model),"model");
    for(uint32_t i=0;i<operands;i++){
        uint32_t typ=r.u(), rank=r.u(); if(typ>1||rank>4)throw std::runtime_error("Operand");
        auto dims=r.vec(rank);uint32_t size=r.u();
        const auto* data=r.take(size);
        ANeuralNetworksOperandType desc{};
        desc.type=typ?ANEURALNETWORKS_INT32:ANEURALNETWORKS_TENSOR_FLOAT32;
        desc.dimensionCount=rank;desc.dimensions=rank?dims.data():nullptr;
        check(ANeuralNetworksModel_addOperand(s.model,&desc),"operand");
        if(size)check(ANeuralNetworksModel_setOperandValue(s.model,i,data,size),"constant");
    }
    const ANeuralNetworksOperationType types[]={
        ANEURALNETWORKS_CONV_2D,ANEURALNETWORKS_LOGISTIC,ANEURALNETWORKS_MUL,
        ANEURALNETWORKS_ADD,ANEURALNETWORKS_SUB,ANEURALNETWORKS_CONCATENATION};
    for(uint32_t i=0;i<operations;i++){
        auto k=r.u(),ni=r.u(),no=r.u();if(k>=6||!ni||no!=1)throw std::runtime_error("Operation");
        auto in=r.vec(ni),out=r.vec(no);
        check(ANeuralNetworksModel_addOperation(s.model,types[k],ni,in.data(),no,out.data()),"operation");
    }
    if(r.p!=s.weights.size())throw std::runtime_error("Trailing graph data");
    check(ANeuralNetworksModel_identifyInputsAndOutputs(s.model,1,&input,1,&output),"io");
    check(ANeuralNetworksModel_relaxComputationFloat32toFloat16(s.model,true),"fp16");
    check(ANeuralNetworksModel_finish(s.model),"finish");
    uint32_t n=0;
    const int countCode=ANeuralNetworks_getDeviceCount(&n);
    __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","DEVICE_COUNT count=%u code=%d",n,countCode);
    if(countCode!=ANEURALNETWORKS_NO_ERROR){probeQualcommTransport();check(countCode,"devices");}
    const ANeuralNetworksDevice* selected=nullptr;
    for(uint32_t i=0;i<n;i++){
        ANeuralNetworksDevice* d=nullptr; int32_t type=0; const char* name=nullptr; const char* version=nullptr;
        int64_t featureLevel=0;
        const int deviceCode=ANeuralNetworks_getDevice(i,&d);
        if(deviceCode!=ANEURALNETWORKS_NO_ERROR||!d){
            __android_log_print(ANDROID_LOG_WARN,"ElevateSPAN","DEVICE_QUERY_ERROR index=%u stage=getDevice code=%d",i,deviceCode);
            continue;
        }
        const int typeCode=ANeuralNetworksDevice_getType(d,&type);
        const int nameCode=ANeuralNetworksDevice_getName(d,&name);
        const int versionCode=ANeuralNetworksDevice_getVersion(d,&version);
        const int featureCode=ANeuralNetworksDevice_getFeatureLevel(d,&featureLevel);
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","DEVICE index=%u name=%s type=%d version=%s feature=%lld typeCode=%d nameCode=%d versionCode=%d featureCode=%d",
            i,name?name:"?",type,version?version:"?",static_cast<long long>(featureLevel),typeCode,nameCode,versionCode,featureCode);
        if(typeCode!=ANEURALNETWORKS_NO_ERROR||type!=ANEURALNETWORKS_DEVICE_ACCELERATOR||selected)continue;
        const ANeuralNetworksDevice* candidate=d;
        std::unique_ptr<bool[]> supported(new bool[operations]{});
        const int supportCode=ANeuralNetworksModel_getSupportedOperationsForDevices(s.model,&candidate,1,supported.get());
        if(supportCode!=ANEURALNETWORKS_NO_ERROR){
            __android_log_print(ANDROID_LOG_WARN,"ElevateSPAN","DEVICE_SUPPORT_ERROR index=%u name=%s code=%d",i,name?name:"?",supportCode);
            continue;
        }
        unsigned count=0;for(unsigned j=0;j<operations;j++)count+=supported[j]?1:0;
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","DEVICE_SUPPORT name=%s supported=%u total=%u",name?name:"?",count,operations);
        if(count==operations)selected=d;
    }
    if(!selected){
        probeQualcommTransport();
        throw std::runtime_error("No accelerator supports entire SPAN graph");
    }
    check(ANeuralNetworksCompilation_createForDevices(s.model,&selected,1,&s.compilation),"compile");
    check(ANeuralNetworksCompilation_setPreference(s.compilation,ANEURALNETWORKS_PREFER_SUSTAINED_SPEED),"preference");
    const auto start=Clock::now();
    check(ANeuralNetworksCompilation_finish(s.compilation),"compile_finish");
    const auto compileMs=elapsed(start);
    s.run(); // Warm up separately from the steady-state timings.
    double sum=0;
    for(int i=0;i<3;i++){auto t=Clock::now();s.run();sum+=elapsed(t);}
    s.tileMs=sum/3;
    if(!std::all_of(s.output.begin(),s.output.end(),[](float x){return std::isfinite(x);}))
        throw std::runtime_error("Nonfinite warmup output");
    const char* name=nullptr;ANeuralNetworksDevice_getName(selected,&name);
    __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","NPU_READY device=%s compileMs=%.1f tileMs=%.2f tile=%u",name?name:"?",compileMs,s.tileMs,T);
}
unsigned tiles(int w,int h){return ((w+CORE-1)/CORE)*((h+CORE-1)/CORE);}
inline uint8_t quant(float x){return static_cast<uint8_t>((std::clamp(x,0.f,1.f)*255.f+0.5f));}
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_hsp1020_elevate_SpanNative_create(JNIEnv* env,jobject,jbyteArray data){
    try{
        auto s=std::make_unique<Session>();
        const auto n=env->GetArrayLength(data);
        if(n<32||n>4*1024*1024)throw std::runtime_error("Weight size");
        s->weights.resize(n);env->GetByteArrayRegion(data,0,n,reinterpret_cast<jbyte*>(s->weights.data()));
        if(env->ExceptionCheck())return 0;
        build(*s);return reinterpret_cast<jlong>(s.release());
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateSPAN","NATIVE_INIT_ERROR %s",e.what());
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;
    }
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_hsp1020_elevate_SpanNative_createQnn(JNIEnv* env,jobject,jbyteArray data,jstring path,jint arch){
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
        s->qnn=std::make_unique<QnnSpanSession>(T);
        const auto init=Clock::now();
        s->qnn->initialize(dir,static_cast<unsigned>(arch),T,model);
        const double compileMs=elapsed(init);
        s->run();
        double sum=0;
        for(int i=0;i<3;i++){auto t=Clock::now();s->run();sum+=elapsed(t);}
        s->tileMs=sum/3;
        if(!std::all_of(s->output.begin(),s->output.end(),[](float x){return std::isfinite(x);}))
            throw std::runtime_error("Nonfinite QNN warmup output");
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","NPU_READY device=QNN_HTP arch=%d compileMs=%.1f tileMs=%.2f tile=%u",arch,compileMs,s->tileMs,T);
        return reinterpret_cast<jlong>(s.release());
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateSPAN","QNN_INIT_ERROR %s",e.what());
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;
    }
}
extern "C" JNIEXPORT jdouble JNICALL
Java_com_hsp1020_elevate_SpanNative_estimateMs(JNIEnv*,jobject,jlong handle,jint w,jint h){
    auto s=reinterpret_cast<Session*>(handle);return s&&w>0&&h>0?s->tileMs*tiles(w,h):1e9;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_hsp1020_elevate_SpanNative_process(JNIEnv* env,jobject,jlong handle,jobject srcBuf,jobject dstBuf,jint w,jint h){
    auto s=reinterpret_cast<Session*>(handle);
    auto src=static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuf));
    auto dst=static_cast<uint8_t*>(env->GetDirectBufferAddress(dstBuf));
    if(!s||!src||!dst||w<1||h<1||w>4096||h>4096||
       env->GetDirectBufferCapacity(srcBuf)<int64_t(w)*h*4||
       env->GetDirectBufferCapacity(dstBuf)<int64_t(w)*h*16)return -1;
    const auto start=Clock::now();
    try{
        for(int y0=0;y0<h;y0+=CORE)for(int x0=0;x0<w;x0+=CORE){
            int sx=std::clamp(x0-int(M),0,std::max(0,w-int(T)));
            int sy=std::clamp(y0-int(M),0,std::max(0,h-int(T)));
            // glReadPixels and texture upload use bottom-up rows; model uses top-down RGB.
            std::fill(s->input.begin(),s->input.end(),0.f);
            for(int y=0;y<int(T)&&sy+y<h;y++)for(int x=0;x<int(T)&&sx+x<w;x++){
                auto p=src+(size_t(h-1-(sy+y))*w+sx+x)*4;
                auto q=s->input.data()+(size_t(y)*T+x)*3;
                for(int c=0;c<3;c++)q[c]=p[c]/255.f;
            }
            s->run();
            if(elapsed(start)>40.)return 1; // Abandon rather than stall the playback queue.
            for(int y=y0;y<std::min(h,y0+int(CORE));y++)for(int x=x0;x<std::min(w,x0+int(CORE));x++){
                const auto p=s->output.data()+(size_t(y-sy)*T+x-sx)*12;
                // The PyTorch ONNX graph has CRD pixel shuffle: c*4+dy*2+dx.
                for(int dy=0;dy<2;dy++)for(int dx=0;dx<2;dx++){
                    auto q=dst+(size_t(2*h-1-(2*y+dy))*2*w+2*x+dx)*4;
                    for(int c=0;c<3;c++){float v=p[c*4+dy*2+dx];if(!std::isfinite(v))return -2;q[c]=quant(v);}
                    q[3]=255;
                }
            }
            if(elapsed(start)>40.)return 1;
        }
        return 0;
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateSPAN","INFERENCE_ERROR %s",e.what());return -3;
    }
}
extern "C" JNIEXPORT void JNICALL
Java_com_hsp1020_elevate_SpanNative_destroy(JNIEnv*,jobject,jlong handle){delete reinterpret_cast<Session*>(handle);}

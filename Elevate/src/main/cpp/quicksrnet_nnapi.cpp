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
#include <time.h>
#include <vector>
#include "quicksrnet_qnn.h"
#include "quicksrnet_pixels.h"

namespace {
constexpr unsigned T=512, M=4, CORE=T-2*M;
using Clock=std::chrono::steady_clock;
double elapsed(Clock::time_point t) { return std::chrono::duration<double,std::milli>(Clock::now()-t).count(); }
void check(int code,const char* stage) {
    if(code!=ANEURALNETWORKS_NO_ERROR) throw std::runtime_error(std::string(stage)+" code="+std::to_string(code));
}
struct Session {
    std::vector<uint8_t> weights;
    ANeuralNetworksModel* model=nullptr;
    ANeuralNetworksCompilation* compilation=nullptr;
    std::vector<uint8_t> input;
    std::vector<uint8_t> output;
    double tileMs=0;
    uint32_t frames=0;
    std::unique_ptr<QnnImageSession> qnn;
    ~Session(){ if(compilation)ANeuralNetworksCompilation_free(compilation); if(model)ANeuralNetworksModel_free(model); }
    std::vector<uint8_t>& inputBytes(){return qnn?qnn->inputBytes():input;}
    const std::vector<uint8_t>& outputBytes() const{return qnn?qnn->outputBytes():output;}
    // Diagnostic timing is sampled without changing the synchronous execution path.
    // Hardware/driver times are reported by the selected NNAPI device, not independent NPU counters.
    void run(bool traceTiming=false,unsigned tileIndex=0){
        if(qnn){qnn->run();return;}
        const auto setupStart=Clock::now();
        ANeuralNetworksExecution* e=nullptr;
        check(ANeuralNetworksExecution_create(compilation,&e),"execution");
        std::unique_ptr<ANeuralNetworksExecution,decltype(&ANeuralNetworksExecution_free)> guard(e,ANeuralNetworksExecution_free);
        int measureCode=-1;
        if(traceTiming)measureCode=ANeuralNetworksExecution_setMeasureTiming(e,true);
        check(ANeuralNetworksExecution_setInput(e,0,nullptr,input.data(),input.size()),"input");
        check(ANeuralNetworksExecution_setOutput(e,0,nullptr,output.data(),output.size()),"output");
        if(!traceTiming){check(ANeuralNetworksExecution_compute(e),"compute");return;}
        const double setupMs=elapsed(setupStart);
        auto threadCpuMs=[](){
            timespec ts{};
            return clock_gettime(CLOCK_THREAD_CPUTIME_ID,&ts)==0
                ? double(ts.tv_sec)*1000.0+double(ts.tv_nsec)/1000000.0 : -1.0;
        };
        const double cpuStart=threadCpuMs();
        const auto computeStart=Clock::now();
        const int computeCode=ANeuralNetworksExecution_compute(e);
        const double wallMs=elapsed(computeStart);
        const double cpuEnd=threadCpuMs();
        const double cpuMs=cpuStart>=0 && cpuEnd>=cpuStart ? cpuEnd-cpuStart : -1.0;
        constexpr uint64_t unavailable=std::numeric_limits<uint64_t>::max();
        uint64_t hardwareNs=unavailable,driverNs=unavailable;
        int hardwareCode=-1,driverCode=-1;
        if(computeCode==ANEURALNETWORKS_NO_ERROR && measureCode==ANEURALNETWORKS_NO_ERROR){
            hardwareCode=ANeuralNetworksExecution_getDuration(e,ANEURALNETWORKS_DURATION_ON_HARDWARE,&hardwareNs);
            driverCode=ANeuralNetworksExecution_getDuration(e,ANEURALNETWORKS_DURATION_IN_DRIVER,&driverNs);
        }
        const double hardwareMs=hardwareCode==ANEURALNETWORKS_NO_ERROR && hardwareNs!=unavailable ? double(hardwareNs)/1e6 : -1.0;
        const double driverMs=driverCode==ANEURALNETWORKS_NO_ERROR && driverNs!=unavailable ? double(driverNs)/1e6 : -1.0;
        auto remainder=[](double total,double part){return total>=0 && part>=0 && total>=part ? total-part : -1.0;};
        // Off-CPU includes scheduler and synchronous blocking time; not a pure driver queue measurement.
        __android_log_print(computeCode?ANDROID_LOG_WARN:ANDROID_LOG_INFO,"ElevateQuickSRNet",
            "NNAPI_TIMING frame=%u tile=%u setupMs=%.3f computeWallMs=%.3f hardwareReportedMs=%.3f driverReportedMs=%.3f driverOtherMs=%.3f runtimeOtherMs=%.3f callerCpuMs=%.3f callerOffCpuMs=%.3f measureCode=%d hardwareCode=%d driverCode=%d computeCode=%d",
            frames,tileIndex,setupMs,wallMs,hardwareMs,driverMs,remainder(driverMs,hardwareMs),
            remainder(wallMs,driverMs),cpuMs,remainder(wallMs,cpuMs),measureCode,hardwareCode,driverCode,computeCode);
        check(computeCode,"compute");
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
    const char* selectedName=nullptr;
    ANeuralNetworksDevice_getName(selected,&selectedName);
    __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet",
        "NNAPI_SELECTED device=%s accelerator=true explicitDeviceCount=1 referenceCpuFallback=false execution=compute timingSample=warmup_first3_every60",selectedName?selectedName:"?");
    check(ANeuralNetworksCompilation_createForDevices(s.model,&selected,1,&s.compilation),"compile");
    check(ANeuralNetworksCompilation_setPreference(s.compilation,ANEURALNETWORKS_PREFER_SUSTAINED_SPEED),"preference");
    const auto start=Clock::now();
    check(ANeuralNetworksCompilation_finish(s.compilation),"compile_finish");
    const auto compileMs=elapsed(start);
    for(size_t i=0;i<s.input.size();++i)s.input[i]=static_cast<uint8_t>(i*131u+i/251u);
    // Frame 0 identifies setup/warmup measurements, tiles 0-3.
    s.run(true,0);
    double sum=0;
    for(int i=0;i<3;i++){auto t=Clock::now();s.run(true,unsigned(i+1));sum+=elapsed(t);}
    s.tileMs=sum/3;
    const char* name=nullptr;ANeuralNetworksDevice_getName(selected,&name);
    __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","NPU_READY device=%s compileMs=%.1f tileMs=%.2f tile=%u",name?name:"?",compileMs,s.tileMs,T);
}
unsigned tiles(int w,int h){return ((w+CORE-1)/CORE)*((h+CORE-1)/CORE);}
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
Java_com_hsp1020_elevate_QuickSrNetNative_createQnn(JNIEnv* env,jobject,jbyteArray data,jstring path,jint arch){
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
        s->qnn=std::make_unique<QnnImageSession>(T);
        const auto init=Clock::now();
        s->qnn->initialize(dir,static_cast<unsigned>(arch),T,model);
        const double compileMs=elapsed(init);
        auto& warm=s->inputBytes();
        for(size_t i=0;i<warm.size();++i)warm[i]=static_cast<uint8_t>(i*131u+i/251u);
        s->run();
        double sum=0;
        for(int i=0;i<3;i++){auto t=Clock::now();s->run();sum+=elapsed(t);}
        s->tileMs=sum/3;
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","NPU_READY device=QNN_HTP arch=%d compileMs=%.1f tileMs=%.2f tile=%u",arch,compileMs,s->tileMs,T);
        return reinterpret_cast<jlong>(s.release());
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_INIT_ERROR %s",e.what());
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;
    }
}
extern "C" JNIEXPORT jdouble JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_estimateMs(JNIEnv*,jobject,jlong handle,jint w,jint h){
    auto s=reinterpret_cast<Session*>(handle);
    if(!s||w<=0||h<=0||int64_t(w)*h>std::numeric_limits<int32_t>::max()/16)return 1e9;
    const unsigned count=tiles(w,h);
    __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","ESTIMATE size=%dx%d tiles=%u tileMs=%.2f margin=%u",w,h,count,s->tileMs,M);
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
    const auto start=Clock::now();
    const uint32_t frame=++s->frames;
    double packMs=0,runMs=0,unpackMs=0;
    unsigned ran=0,completed=0;
    const bool trace=frame<=3||frame%60==0;
    auto report=[&](int code,const char* stage){
        if(trace||code!=0)__android_log_print(code?ANDROID_LOG_WARN:ANDROID_LOG_INFO,"ElevateQuickSRNet",
            "FRAME_TIMING frame=%u code=%d stage=%s tiles=%u/%u ran=%u packMs=%.2f npuMs=%.2f unpackMs=%.2f totalMs=%.2f",
            frame,code,stage,completed,tiles(w,h),ran,packMs,runMs,unpackMs,elapsed(start));
        return code;
    };
    try{
        auto& pixelsIn=s->inputBytes();
        const auto& pixelsOut=s->outputBytes();
        const bool planar=bool(s->qnn);
        constexpr size_t plane=size_t(T)*T;
        for(int y0=0;y0<h;y0+=CORE)for(int x0=0;x0<w;x0+=CORE){
            const int sx=std::clamp(x0-int(M),0,std::max(0,w-int(T)));
            const int sy=std::clamp(y0-int(M),0,std::max(0,h-int(T)));
            const int columns=std::min(int(T),w-sx),rows=std::min(int(T),h-sy);
            const auto packStart=Clock::now();
            if(w<int(T)||h<int(T))std::fill(pixelsIn.begin(),pixelsIn.end(),uint8_t(0));
            for(int y=0;y<rows;++y){
                const auto* rgba=src+(size_t(h-1-(sy+y))*w+sx)*4;
                quicksrnet_pixels::packRow(rgba,pixelsIn.data(),size_t(y)*T,plane,columns,planar);
            }
            const double tilePack=elapsed(packStart);packMs+=tilePack;
            const auto runStart=Clock::now();
            s->run(trace,ran+1);++ran;
            const double tileRun=elapsed(runStart);runMs+=tileRun;
            const auto unpackStart=Clock::now();
            const int x1=std::min(w,x0+int(CORE)),y1=std::min(h,y0+int(CORE));
            for(int y=y0;y<y1;++y){
                auto* top=dst+(size_t(2*h-1-2*y)*2*w+2*x0)*4;
                auto* bottom=top-size_t(2*w)*4;
                quicksrnet_pixels::unpackRow(pixelsOut.data(),top,bottom,
                    size_t(y-sy)*T+x0-sx,plane,x1-x0,planar);
            }
            const double tileUnpack=elapsed(unpackStart);unpackMs+=tileUnpack;++completed;
            if(frame==1)__android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet",
                "TILE_TIMING index=%u/%u packMs=%.2f npuMs=%.2f unpackMs=%.2f",completed,tiles(w,h),tilePack,tileRun,tileUnpack);
        }
        return report(0,"complete");
    }catch(const std::exception& e){
        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","INFERENCE_ERROR %s",e.what());return report(-3,"exception");
    }
}
extern "C" JNIEXPORT void JNICALL
Java_com_hsp1020_elevate_QuickSrNetNative_destroy(JNIEnv*,jobject,jlong handle){delete reinterpret_cast<Session*>(handle);}

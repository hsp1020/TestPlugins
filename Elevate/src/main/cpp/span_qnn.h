// ONNX Runtime's public C API; the QNN EP selects only Qualcomm HTP.
#pragma once
#include <onnxruntime_c_api.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cstdlib>
#include <vector>
#include <stdexcept>
#include <string>

namespace {
class QnnSpanSession {
    const OrtApi* api=nullptr;
    OrtEnv* env=nullptr;
    OrtSessionOptions* options=nullptr;
    OrtSession* session=nullptr;
    OrtMemoryInfo* memory=nullptr;
    OrtValue* inputValue=nullptr;
    OrtValue* outputValue=nullptr;
    std::vector<void*> libraries;
    const size_t pixels;
    std::vector<float> input, output;
    void checkOrt(OrtStatus* status,const char* stage) {
        if(!status)return;
        std::string message=api->GetErrorMessage(status);
        api->ReleaseStatus(status);
        throw std::runtime_error(std::string(stage)+": "+message);
    }
    void* load(const std::string& path) {
        (void)dlerror();
        void* handle=dlopen(path.c_str(),RTLD_NOW|RTLD_LOCAL);
        if(!handle){
            const char* error=dlerror();
            throw std::runtime_error("QNN dlopen "+path+": "+(error?error:"unknown"));
        }
        libraries.push_back(handle);
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","QNN_LIBRARY_OK name=%s",path.substr(path.find_last_of('/')+1).c_str());
        return handle;
    }
public:
    explicit QnnSpanSession(unsigned tile):pixels(size_t(tile)*tile),input(pixels*3),output(pixels*12){}
    QnnSpanSession(const QnnSpanSession&)=delete;
    QnnSpanSession& operator=(const QnnSpanSession&)=delete;
    ~QnnSpanSession(){
        if(api){
            if(outputValue)api->ReleaseValue(outputValue);
            if(inputValue)api->ReleaseValue(inputValue);
            if(memory)api->ReleaseMemoryInfo(memory);
            if(session)api->ReleaseSession(session);
            if(options)api->ReleaseSessionOptions(options);
            if(env)api->ReleaseEnv(env);
        }
        for(auto it=libraries.rbegin();it!=libraries.rend();++it)dlclose(*it);
    }
    void initialize(const std::string& dir, const std::string& soc, unsigned tile,
                    const std::vector<uint8_t>& model) {
        // The app-local DSP skeleton is consumed by FastRPC; no system paths are altered.
        // Keep the original paths for other libraries. The private cache directory is stable.
        const char* old=std::getenv("ADSP_LIBRARY_PATH");
        std::string path=dir;
        if(old&&*old){std::string previous(old);if(previous!=dir&&previous.rfind(dir+";",0)!=0)path+=";"+previous;else path=previous;}
        else path+=";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
        if(setenv("ADSP_LIBRARY_PATH",path.c_str(),1)!=0)throw std::runtime_error("ADSP_LIBRARY_PATH");
        load("libcdsprpc.so"); // Normal loader API, already verified on SM-X900.
        load(dir+"/libQnnSystem.so");
        load(dir+"/libQnnHtpPrepare.so");
        load(dir+"/libQnnHtpV69Stub.so");
        load(dir+"/libQnnHtp.so");
        void* ort=load(dir+"/libonnxruntime.so");
        auto getBase=reinterpret_cast<decltype(&OrtGetApiBase)>(dlsym(ort,"OrtGetApiBase"));
        if(!getBase)throw std::runtime_error("OrtGetApiBase missing");
        const auto* base=getBase();
        if(!base||(api=base->GetApi(ORT_API_VERSION))==nullptr)throw std::runtime_error("ORT API version unavailable");
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","QNN_INIT_START soc=%s arch=69 ort=%s",soc.c_str(),base->GetVersionString());
        checkOrt(api->CreateEnv(ORT_LOGGING_LEVEL_WARNING,"ElevateSPAN-QNN",&env),"CreateEnv");
        checkOrt(api->CreateSessionOptions(&options),"CreateSessionOptions");
        checkOrt(api->SetIntraOpNumThreads(options,1),"threads");
        checkOrt(api->SetSessionGraphOptimizationLevel(options,ORT_ENABLE_ALL),"optimize");
        checkOrt(api->AddSessionConfigEntry(options,"session.disable_cpu_ep_fallback","1"),"no CPU fallback");
        const std::string backend=dir+"/libQnnHtp.so";
        const char* keys[]={"backend_path","htp_arch","soc_model","enable_htp_fp16_precision","htp_performance_mode","offload_graph_io_quantization"};
        const char* values[]={backend.c_str(),"69",soc.c_str(),"1","sustained_high_performance","0"};
        checkOrt(api->SessionOptionsAppendExecutionProvider(options,"QNN",keys,values,6),"QNN HTP provider");
        checkOrt(api->CreateSessionFromArray(env,model.data(),model.size(),options,&session),"QNN HTP graph");
        api->ReleaseSessionOptions(options);options=nullptr;
        checkOrt(api->CreateCpuMemoryInfo(OrtArenaAllocator,OrtMemTypeDefault,&memory),"memory");
        const int64_t inShape[]={1,3,tile,tile},outShape[]={1,12,tile,tile};
        checkOrt(api->CreateTensorWithDataAsOrtValue(memory,input.data(),input.size()*sizeof(float),
                 inShape,4,ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT,&inputValue),"input tensor");
        checkOrt(api->CreateTensorWithDataAsOrtValue(memory,output.data(),output.size()*sizeof(float),
                 outShape,4,ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT,&outputValue),"output tensor");
        __android_log_print(ANDROID_LOG_INFO,"ElevateSPAN","QNN_GRAPH_READY backend=HTP cpuFallback=false");
    }
    void run(const std::vector<float>& src,std::vector<float>& dst){
        // ONNX Conv uses NCHW; keep the existing RGB tile and CRD shuffle code unchanged.
        for(size_t i=0;i<pixels;i++)for(size_t c=0;c<3;c++)input[c*pixels+i]=src[i*3+c];
        const char* inputs[]={"input"};const char* outputs[]={"output"};
        const OrtValue* in[]={inputValue};OrtValue* out[]={outputValue};
        checkOrt(api->Run(session,nullptr,inputs,in,1,outputs,1,out),"QNN HTP execute");
        if(out[0]!=outputValue){
            if(out[0])api->ReleaseValue(out[0]);
            throw std::runtime_error("QNN output buffer changed");
        }
        for(size_t i=0;i<pixels;i++)for(size_t c=0;c<12;c++)dst[i*12+c]=output[c*pixels+i];
    }
};
}

// ONNX Runtime's public C API; the QNN EP selects only Qualcomm HTP.
#pragma once
#include <onnxruntime_c_api.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cstdlib>
#include <array>
#include <memory>
#include <cstring>
#include <vector>
#include <stdexcept>
#include <string>

namespace {
class QnnImageSession {
    const OrtApi* api=nullptr;
    OrtEnv* env=nullptr;
    OrtSessionOptions* options=nullptr;
    OrtSession* session=nullptr;
    bool registered=false;
    OrtMemoryInfo* memory=nullptr;
    OrtValue* inputValue=nullptr;
    OrtValue* outputValue=nullptr;
    OrtValue* inputSecond=nullptr;
    OrtValue* outputSecond=nullptr;
    OrtAllocator* sharedAllocator=nullptr;
    bool releaseSharedAllocator=false;
    uint8_t* sharedInput=nullptr;
    uint8_t* sharedOutput=nullptr;
    const unsigned width,height,batch,variant;

    static bool sharedName(const char* name){return name&&std::strcmp(name,"QnnHtpShared")==0;}
    void verifyShared(OrtValue* v,const char* stage){
        const OrtMemoryInfo* info=nullptr;const char* name=nullptr;
        checkOrt(api->GetTensorMemoryInfo(v,&info),stage);
        checkOrt(api->MemoryInfoGetName(info,&name),stage);
        if(!sharedName(name))throw std::runtime_error(std::string(stage)+" non-QNN shared tensor");
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_SHARED_TENSOR stage=%s allocator=%s",stage,name);
    }
    void validateTensor(bool isInput,const int64_t* expect){
        OrtTypeInfo* raw=nullptr;
        checkOrt(isInput?api->SessionGetInputTypeInfo(session,0,&raw):api->SessionGetOutputTypeInfo(session,0,&raw),"candidate type");
        auto release=[&](OrtTypeInfo* p){if(p)api->ReleaseTypeInfo(p);};
        std::unique_ptr<OrtTypeInfo,decltype(release)> guard(raw,release);
        const OrtTensorTypeAndShapeInfo* tensor=nullptr;
        checkOrt(api->CastTypeInfoToTensorInfo(raw,&tensor),"candidate tensor");
        if(!tensor)throw std::runtime_error("Candidate tensor type unavailable");
        ONNXTensorElementDataType element{};size_t count=0;int64_t shape[4]{};
        checkOrt(api->GetTensorElementType(tensor,&element),"candidate element");
        checkOrt(api->GetDimensionsCount(tensor,&count),"candidate rank");
        if(count!=4||element!=ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8)throw std::runtime_error("Candidate shape/type unsupported");
        checkOrt(api->GetDimensions(tensor,shape,4),"candidate dimensions");
        for(unsigned i=0;i<4;++i)if(shape[i]!=expect[i])throw std::runtime_error("Candidate static shape mismatch");
    }
    std::vector<void*> libraries;
    const size_t pixels;
    std::vector<uint8_t> input, output;
    std::vector<uint8_t> secondInput,secondOutput;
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
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_LIBRARY_OK name=%s",path.substr(path.find_last_of('/')+1).c_str());
        return handle;
    }
public:
    explicit QnnImageSession(unsigned tile):QnnImageSession(tile,tile,1,0){}
    QnnImageSession(unsigned w,unsigned h,unsigned n,unsigned v):
        width(w),height(h),batch(n),variant(v),pixels(size_t(w)*h*n),
        input(v==2?0:pixels*3),output(v==2?0:pixels*12),
        secondInput(v==6?pixels*3:0),secondOutput(v==6?pixels*12:0){}
    QnnImageSession(const QnnImageSession&)=delete;
    QnnImageSession& operator=(const QnnImageSession&)=delete;
    ~QnnImageSession(){
        if(api){
            if(outputSecond)api->ReleaseValue(outputSecond);
            if(inputSecond)api->ReleaseValue(inputSecond);
            if(outputValue)api->ReleaseValue(outputValue);
            if(inputValue)api->ReleaseValue(inputValue);
            if(releaseSharedAllocator&&sharedAllocator)api->ReleaseAllocator(sharedAllocator);
            if(memory)api->ReleaseMemoryInfo(memory);
            if(session)api->ReleaseSession(session);
            if(options)api->ReleaseSessionOptions(options);
            if(registered&&env){
                if(auto* error=api->UnregisterExecutionProviderLibrary(env,"QNNExecutionProvider")){
                    __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_UNREGISTER_ERROR %s",api->GetErrorMessage(error));
                    api->ReleaseStatus(error);
                }
            }
            if(env)api->ReleaseEnv(env);
        }
        for(auto it=libraries.rbegin();it!=libraries.rend();++it)dlclose(*it);
    }
    void initialize(const std::string& dir, unsigned arch, unsigned /*tile*/,
                    const std::vector<uint8_t>& model,const std::string& profilePath={}) {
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
        load(dir+"/libQnnHtpV"+std::to_string(arch)+"Stub.so");
        load(dir+"/libQnnHtp.so");
        void* ort=load(dir+"/libonnxruntime.so");
        auto getBase=reinterpret_cast<decltype(&OrtGetApiBase)>(dlsym(ort,"OrtGetApiBase"));
        if(!getBase)throw std::runtime_error("OrtGetApiBase missing");
        const auto* base=getBase();
        if(!base||(api=base->GetApi(ORT_API_VERSION))==nullptr)throw std::runtime_error("ORT API version unavailable");
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_INIT_START arch=%u ort=%s",arch,base->GetVersionString());
        checkOrt(api->CreateEnv(ORT_LOGGING_LEVEL_WARNING,"ElevateQuickSRNet-QNN",&env),"CreateEnv");
        checkOrt(api->CreateSessionOptions(&options),"CreateSessionOptions");
        checkOrt(api->SetIntraOpNumThreads(options,1),"threads");
        checkOrt(api->SetSessionGraphOptimizationLevel(options,ORT_ENABLE_ALL),"optimize");
        checkOrt(api->AddSessionConfigEntry(options,"session.disable_cpu_ep_fallback","1"),"no CPU fallback");
        checkOrt(api->AddSessionConfigEntry(options,"session.record_ep_graph_assignment_info","1"),"EP assignment");
        const std::string ep=dir+"/libonnxruntime_providers_qnn.so";
        checkOrt(api->RegisterExecutionProviderLibrary(env,"QNNExecutionProvider",ep.c_str()),"QNN provider library");
        registered=true;
        const OrtEpDevice* const* devices=nullptr;size_t numDevices=0;
        checkOrt(api->GetEpDevices(env,&devices,&numDevices),"QNN EP devices");
        const OrtEpDevice* selected=nullptr;
        for(size_t i=0;i<numDevices;i++){
            const char* name=api->EpDevice_EpName(devices[i]);
            const auto* hardware=api->EpDevice_Device(devices[i]);
            const int type=hardware?int(api->HardwareDevice_Type(hardware)):-1;
            __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_EP_DEVICE name=%s type=%d",name?name:"?",type);
            if(name&&std::string(name)=="QNNExecutionProvider"&&
               (!selected||type==OrtHardwareDeviceType_NPU))selected=devices[i];
        }
        if(!selected)throw std::runtime_error("QNN EP device not found");
        const std::string backend=dir+"/libQnnHtp.so";
        // The runtime identifies the real SoC. The selected stub/skel matches its HTP
        // revision; do not force a stale ORT SoC enum or select a CPU/GPU backend.
        std::vector<const char*> keys={"backend_path","htp_performance_mode","offload_graph_io_quantization"};
        std::vector<const char*> values={backend.c_str(),variant==7?"burst":"sustained_high_performance","0"};
        auto option=[&](const char* key,const char* value){keys.push_back(key);values.push_back(value);};
        if(variant==2)option("enable_htp_shared_memory_allocator","1");
        if(variant==4)option("htp_graph_finalization_optimization_mode","3");
        if(variant==8){
            if(profilePath.empty())throw std::runtime_error("QNN profiling output path unavailable");
            option("profiling_level","basic");option("profiling_file_path",profilePath.c_str());
        }
        if(variant)__android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_CANDIDATE_OPTIONS variant=%u w=%u h=%u batch=%u performance=%s shared=%d finalize=%d profileBasic=%d",variant,width,height,batch,values[1],variant==2,variant==4?3:0,variant==8);
        const OrtEpDevice* selectedDevices[]={selected};
        checkOrt(api->SessionOptionsAppendExecutionProvider_V2(options,env,selectedDevices,1,keys.data(),values.data(),keys.size()),"QNN HTP provider");
        checkOrt(api->CreateSessionFromArray(env,model.data(),model.size(),options,&session),"QNN HTP graph");
        const OrtEpAssignedSubgraph* const* subgraphs=nullptr;size_t subgraphCount=0,assigned=0;
        checkOrt(api->Session_GetEpGraphAssignmentInfo(session,&subgraphs,&subgraphCount),"QNN graph assignment");
        for(size_t i=0;i<subgraphCount;i++){
            const char* provider=nullptr;
            const OrtEpAssignedNode* const* nodes=nullptr;size_t count=0;
            checkOrt(api->EpAssignedSubgraph_GetEpName(subgraphs[i],&provider),"EP name");
            checkOrt(api->EpAssignedSubgraph_GetNodes(subgraphs[i],&nodes,&count),"EP nodes");
            __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_GRAPH_ASSIGNMENT provider=%s nodes=%zu",provider?provider:"?",count);
            if(!provider||std::string(provider)!="QNNExecutionProvider")throw std::runtime_error("Non-QNN graph assignment");
            assigned+=count;
        }
        if(!assigned)throw std::runtime_error("No QNN graph nodes assigned");
        api->ReleaseSessionOptions(options);options=nullptr;
        const int64_t inShape[]={batch,3,height,width},outShape[]={batch,12,height,width};
        if(variant){validateTensor(true,inShape);validateTensor(false,outShape);}
        if(variant==2){
            // Request the EP host-accessible allocator; if the plugin does not expose
            // one by device, request the documented QnnHtpShared session allocator.
            const auto* epInfo=api->EpDevice_MemoryInfo(selected,OrtDeviceMemoryType_HOST_ACCESSIBLE);
            if(epInfo){
                const char* name=nullptr;
                checkOrt(api->MemoryInfoGetName(epInfo,&name),"QNN shared EP memory name");
                if(sharedName(name)){
                    // This lookup may be unregistered in this plugin runtime.
                    // Try the documented session QnnHtpShared allocator below;
                    // either way the actual tensor allocator is validated.
                    if(auto* error=api->GetSharedAllocator(env,epInfo,&sharedAllocator)){
                        __android_log_print(ANDROID_LOG_WARN,"ElevateQuickSRNet","QNN_SHARED_EP_LOOKUP_ERROR %s",api->GetErrorMessage(error));
                        api->ReleaseStatus(error);sharedAllocator=nullptr;
                    }
                }
            }
            if(!sharedAllocator){
                __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_SHARED_ALLOCATOR_SESSION_LOOKUP allocator=QnnHtpShared");
                checkOrt(api->CreateMemoryInfo("QnnHtpShared",OrtDeviceAllocator,0,OrtMemTypeDefault,&memory),"QNN shared memory info");
                checkOrt(api->CreateAllocator(session,memory,&sharedAllocator),"QNN shared allocator");
                releaseSharedAllocator=true;
            }
            if(!sharedAllocator)throw std::runtime_error("QNN shared allocator unavailable");
            const OrtMemoryInfo* allocatorInfo=nullptr;const char* allocatorName=nullptr;
            checkOrt(api->AllocatorGetInfo(sharedAllocator,&allocatorInfo),"QNN shared allocator info");
            checkOrt(api->MemoryInfoGetName(allocatorInfo,&allocatorName),"QNN shared allocator name");
            if(!sharedName(allocatorName))throw std::runtime_error("QNN shared allocator resolved to different memory");
            // These are actual shared-allocator owned tensors, not CPU vectors with a flag.
            checkOrt(api->CreateTensorAsOrtValue(sharedAllocator,inShape,4,ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8,&inputValue),"QNN shared input tensor");
            checkOrt(api->CreateTensorAsOrtValue(sharedAllocator,outShape,4,ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8,&outputValue),"QNN shared output tensor");
            verifyShared(inputValue,"input");verifyShared(outputValue,"output");
            void* ip=nullptr;void* op=nullptr;
            checkOrt(api->GetTensorMutableData(inputValue,&ip),"QNN shared input pointer");
            checkOrt(api->GetTensorMutableData(outputValue,&op),"QNN shared output pointer");
            if(!ip||!op)throw std::runtime_error("QNN shared buffer unavailable");
            sharedInput=static_cast<uint8_t*>(ip);sharedOutput=static_cast<uint8_t*>(op);
            __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_SHARED_ALLOCATED allocator=%s inputBytes=%zu outputBytes=%zu",allocatorName,pixels*3,pixels*12);
        }else{
            checkOrt(api->CreateCpuMemoryInfo(OrtArenaAllocator,OrtMemTypeDefault,&memory),"memory");
            auto bind=[&](std::vector<uint8_t>& data,const int64_t* shape,OrtValue** tensor,const char* stage){
                checkOrt(api->CreateTensorWithDataAsOrtValue(memory,data.data(),data.size(),shape,4,ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8,tensor),stage);
            };
            bind(input,inShape,&inputValue,"input tensor");
            bind(output,outShape,&outputValue,"output tensor");
            if(variant==6){bind(secondInput,inShape,&inputSecond,"pipeline input tensor");bind(secondOutput,outShape,&outputSecond,"pipeline output tensor");}
        }
        __android_log_print(ANDROID_LOG_INFO,"ElevateQuickSRNet","QNN_GRAPH_READY backend=HTP cpuFallback=false");
    }
    std::vector<uint8_t>& inputBytes(){return input;}
    const std::vector<uint8_t>& outputBytes() const{return output;}
    uint8_t* candidateInput(unsigned slot=0){return variant==2?sharedInput:slot?secondInput.data():input.data();}
    const uint8_t* candidateOutput(unsigned slot=0) const {return variant==2?sharedOutput:slot?secondOutput.data():output.data();}
    size_t candidateInputSize() const{return pixels*3;}
    void run(unsigned slot=0){
        OrtValue* iv=slot?inputSecond:inputValue;OrtValue* ov=slot?outputSecond:outputValue;
        const char* inputs[]={"input"};const char* outputs[]={"output"};
        const OrtValue* in[]={iv};OrtValue* out[]={ov};
        checkOrt(api->Run(session,nullptr,inputs,in,1,outputs,1,out),"QNN HTP execute");
        if(out[0]!=ov){
            if(out[0])api->ReleaseValue(out[0]);
            throw std::runtime_error("QNN output buffer changed");
        }
    }
};
}

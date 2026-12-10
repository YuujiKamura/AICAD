#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <d3d11.h>
#include <dxgi.h>
#include <wrl/client.h>
#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>

using Microsoft::WRL::ComPtr;

namespace {

class Handle {
public:
    explicit Handle(HANDLE value) : value_(value) {}
    ~Handle() { if (value_ && value_ != INVALID_HANDLE_VALUE) CloseHandle(value_); }
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    HANDLE get() const { return value_; }
    explicit operator bool() const { return value_ && value_ != INVALID_HANDLE_VALUE; }
private:
    HANDLE value_;
};

void check(HRESULT result, const char* operation) {
    if (FAILED(result)) {
        char message[128];
        std::snprintf(message, sizeof(message), "%s failed (0x%08lx)", operation, static_cast<unsigned long>(result));
        throw std::runtime_error(message);
    }
}

void throwJava(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
}

std::string utf8(JNIEnv* env, jstring value) {
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) throw std::runtime_error("Could not read JNI string");
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

std::wstring wide(JNIEnv* env, jstring value) {
    const jchar* chars = env->GetStringChars(value, nullptr);
    if (!chars) throw std::runtime_error("Could not read JNI string");
    std::wstring result(chars, chars + env->GetStringLength(value));
    env->ReleaseStringChars(value, chars);
    return result;
}

bool waitIo(HANDLE file, OVERLAPPED& io, HANDLE stop, DWORD time, DWORD& bytes) {
    HANDLE waiters[] = {io.hEvent, stop};
    const DWORD result = WaitForMultipleObjects(stop ? 2 : 1, waiters, FALSE, time);
    if (result == WAIT_OBJECT_0) return GetOverlappedResult(file, &io, &bytes, FALSE) != 0;
    CancelIoEx(file, &io);
    GetOverlappedResult(file, &io, &bytes, TRUE);
    return false;
}

class Surface {
public:
    Surface(std::wstring pipe, std::string tab)
        : pipe_(std::move(pipe)), tab_(std::move(tab)),
          stop_(CreateEventW(nullptr, TRUE, FALSE, nullptr)),
          eventPipe_(CreateNamedPipeW(
              (LR"(\\.\pipe\ghostty-surface-evt-)" + std::to_wstring(GetCurrentProcessId())).c_str(),
              PIPE_ACCESS_INBOUND | FILE_FLAG_OVERLAPPED | FILE_FLAG_FIRST_PIPE_INSTANCE,
              PIPE_TYPE_BYTE | PIPE_WAIT | PIPE_REJECT_REMOTE_CLIENTS, 1, 0, 512, 0, nullptr)),
          eventIo_(CreateEventW(nullptr, TRUE, FALSE, nullptr)) {
        if (!stop_ || !eventPipe_ || !eventIo_) throw std::runtime_error("Could not create Ghostty event pipe");
        check(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            nullptr, 0, D3D11_SDK_VERSION, &device_, nullptr, &context_), "D3D11CreateDevice");
        receiver_ = std::thread([this] { receive(); });
    }

    ~Surface() {
        SetEvent(stop_.get());
        if (receiver_.joinable()) receiver_.join();
        if (attached_) {
            try { command("SET_TAB_SURFACE|" + tab_ + "|right|0|clear\n"); }
            catch (const std::exception&) {}
        }
    }

    std::string drain() {
        std::lock_guard lock(eventsMutex_);
        std::string batch;
        batch.swap(events_);
        return batch;
    }

    bool publish(int width, int height, const void* pixels) {
        if (width != width_ || height != height_) resize(width, height);
        const HRESULT acquired = mutex_->AcquireSync(0, 50);
        if (acquired == WAIT_TIMEOUT) return false;
        if (acquired != S_OK) throw std::runtime_error("Could not acquire Ghostty texture mutex");
        context_->UpdateSubresource(texture_.Get(), 0, nullptr, pixels, width * 4, 0);
        context_->Flush();
        check(mutex_->ReleaseSync(0), "ReleaseSync");

        char handle[48];
        std::snprintf(handle, sizeof(handle), "0x%llx",
            static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(sharedHandle_)));
        auto response = command("SET_TAB_SURFACE|" + tab_ + "|right|auto|" +
            std::to_string(GetCurrentProcessId()) + "|" + handle + "|QUlDQUQ=\n");
        if (response.rfind("OK|", 0) != 0) throw std::runtime_error("Ghostty SET_TAB_SURFACE: " + response);
        // A numeric selector is positional. Pin the slot to the resolved tab after the first attach.
        constexpr char prefix[] = "OK|tab_id=";
        if (!attached_ && response.rfind(prefix, 0) == 0) {
            constexpr auto start = sizeof(prefix) - 1;
            const auto end = response.find('|', start);
            if (end != std::string::npos) tab_ = "id=" + response.substr(start, end - start);
        }
        attached_ = true;
        previousTexture_.Reset();
        return true;
    }

private:
    void resize(int width, int height) {
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = width;
        desc.Height = height;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        desc.MiscFlags = D3D11_RESOURCE_MISC_SHARED_KEYEDMUTEX;
        ComPtr<ID3D11Texture2D> texture;
        check(device_->CreateTexture2D(&desc, nullptr, &texture), "CreateTexture2D");
        ComPtr<IDXGIResource> resource;
        check(texture.As(&resource), "QueryInterface IDXGIResource");
        check(resource->GetSharedHandle(&sharedHandle_), "GetSharedHandle");
        check(texture.As(&mutex_), "QueryInterface IDXGIKeyedMutex");
        // Keep the last texture alive until Ghostty has accepted its replacement.
        if (!previousTexture_) previousTexture_ = texture_;
        texture_ = std::move(texture);
        width_ = width;
        height_ = height;
    }

    std::string command(const std::string& request) const {
        if (!WaitNamedPipeW(pipe_.c_str(), 1000)) throw std::runtime_error("Ghostty control pipe unavailable");
        Handle pipe(CreateFileW(pipe_.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr,
            OPEN_EXISTING, FILE_FLAG_OVERLAPPED, nullptr));
        Handle event(CreateEventW(nullptr, TRUE, FALSE, nullptr));
        if (!pipe || !event) throw std::runtime_error("Could not open Ghostty control pipe");
        OVERLAPPED io{};
        io.hEvent = event.get();
        DWORD bytes = 0;
        if (!WriteFile(pipe.get(), request.data(), static_cast<DWORD>(request.size()), &bytes, &io)) {
            if (GetLastError() != ERROR_IO_PENDING || !waitIo(pipe.get(), io, nullptr, 1000, bytes)) {
                throw std::runtime_error("Could not write Ghostty control command");
            }
        }
        if (bytes != request.size()) throw std::runtime_error("Incomplete Ghostty command write");
        ResetEvent(event.get());
        io = {};
        io.hEvent = event.get();
        char reply[4096];
        if (!ReadFile(pipe.get(), reply, sizeof(reply), &bytes, &io)) {
            if (GetLastError() != ERROR_IO_PENDING || !waitIo(pipe.get(), io, nullptr, 2000, bytes)) {
                throw std::runtime_error("Could not read Ghostty control reply");
            }
        }
        return std::string(reply, bytes);
    }

    void receive() {
        while (WaitForSingleObject(stop_.get(), 0) == WAIT_TIMEOUT) {
            OVERLAPPED io{};
            io.hEvent = eventIo_.get();
            ResetEvent(io.hEvent);
            DWORD bytes = 0;
            if (!ConnectNamedPipe(eventPipe_.get(), &io)) {
                const auto error = GetLastError();
                if (error != ERROR_PIPE_CONNECTED &&
                    (error != ERROR_IO_PENDING || !waitIo(eventPipe_.get(), io, stop_.get(), INFINITE, bytes))) break;
            }
            char message[512];
            ResetEvent(eventIo_.get());
            io = {};
            io.hEvent = eventIo_.get();
            bool received = ReadFile(eventPipe_.get(), message, sizeof(message), &bytes, &io) != 0;
            if (!received && GetLastError() == ERROR_IO_PENDING) {
                received = waitIo(eventPipe_.get(), io, stop_.get(), 200, bytes);
            }
            DisconnectNamedPipe(eventPipe_.get());
            if (received && bytes && message[bytes - 1] == '\n') {
                std::lock_guard lock(eventsMutex_);
                if (events_.size() > 32768) events_.clear();
                events_.append(message, bytes);
            }
        }
    }

    const std::wstring pipe_;
    std::string tab_;
    const Handle stop_, eventPipe_, eventIo_;
    std::thread receiver_;
    std::mutex eventsMutex_;
    std::string events_;
    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11DeviceContext> context_;
    ComPtr<ID3D11Texture2D> texture_, previousTexture_;
    ComPtr<IDXGIKeyedMutex> mutex_;
    HANDLE sharedHandle_ = nullptr; // Legacy DXGI shared handle, owned by the texture.
    int width_ = 0, height_ = 0;
    bool attached_ = false;
};

Surface& surface(jlong id) { return *reinterpret_cast<Surface*>(id); }

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_jpaver_trianglelist_cadview_GhosttyNative_create(JNIEnv* env, jobject, jstring pipe, jstring tab) {
    try { return reinterpret_cast<jlong>(new Surface(wide(env, pipe), utf8(env, tab))); }
    catch (const std::exception& error) { throwJava(env, error); return 0; }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jpaver_trianglelist_cadview_GhosttyNative_drain(JNIEnv* env, jobject, jlong id) {
    try { return env->NewStringUTF(surface(id).drain().c_str()); }
    catch (const std::exception& error) { throwJava(env, error); return nullptr; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_jpaver_trianglelist_cadview_GhosttyNative_publish(
    JNIEnv* env, jobject, jlong id, jint width, jint height, jintArray argb) {
    if (width < 1 || width > 4096 || height < 1 || height > 4096 ||
        env->GetArrayLength(argb) != width * height) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid BGRA buffer dimensions");
        return JNI_FALSE;
    }
    jint* pixels = env->GetIntArrayElements(argb, nullptr);
    if (!pixels) return JNI_FALSE;
    jboolean result = JNI_FALSE;
    try { result = surface(id).publish(width, height, pixels) ? JNI_TRUE : JNI_FALSE; }
    catch (const std::exception& error) { throwJava(env, error); }
    env->ReleaseIntArrayElements(argb, pixels, JNI_ABORT);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_jpaver_trianglelist_cadview_GhosttyNative_destroy(JNIEnv*, jobject, jlong id) {
    delete reinterpret_cast<Surface*>(id);
}

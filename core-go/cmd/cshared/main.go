package main

/*
#include <stdlib.h>
#include <stdint.h>

typedef int (*protect_cb_t)(int fd);
typedef char* (*resolve_app_cb_t)(int proto, const char* src_ip, int src_port, const char* dst_ip, int dst_port);
typedef char* (*select_route_cb_t)(const char* pkg, const char* domain, const char* dst_ip, int dst_port, const char* proto);
typedef void (*telemetry_cb_t)(const char* json_batch);

static protect_cb_t g_protect_cb = NULL;
static resolve_app_cb_t g_resolve_app_cb = NULL;
static select_route_cb_t g_select_route_cb = NULL;
static telemetry_cb_t g_telemetry_cb = NULL;

static void register_cbs(protect_cb_t p, resolve_app_cb_t r, select_route_cb_t s, telemetry_cb_t t) {
    g_protect_cb = p;
    g_resolve_app_cb = r;
    g_select_route_cb = s;
    g_telemetry_cb = t;
}

static int call_protect(int fd) {
    if (!g_protect_cb) return 1;
    return g_protect_cb(fd);
}

static char* call_resolve_app(int proto, const char* src_ip, int src_port, const char* dst_ip, int dst_port) {
    if (!g_resolve_app_cb) return NULL;
    return g_resolve_app_cb(proto, src_ip, src_port, dst_ip, dst_port);
}

static char* call_select_route(const char* pkg, const char* domain, const char* dst_ip, int dst_port, const char* proto) {
    if (!g_select_route_cb) return NULL;
    return g_select_route_cb(pkg, domain, dst_ip, dst_port, proto);
}

static void call_telemetry(const char* json_batch) {
    if (!g_telemetry_cb) return;
    g_telemetry_cb(json_batch);
}
*/
import "C"

import (
	"unsafe"

	"avtoshield-core/pkg/protect"
	"avtoshield-core/pkg/protocol"
)

var globalRuntime = NewRuntime()

//export AvtoShieldRegisterCallbacks
func AvtoShieldRegisterCallbacks(
	protectCb C.protect_cb_t,
	resolveAppCb C.resolve_app_cb_t,
	selectRouteCb C.select_route_cb_t,
	telemetryCb C.telemetry_cb_t,
) {
	C.register_cbs(protectCb, resolveAppCb, selectRouteCb, telemetryCb)

	protect.SetProtect(func(fd int) bool {
		return C.call_protect(C.int(fd)) != 0
	})

	protect.SetResolveApp(func(proto int, srcIP string, srcPort int, dstIP string, dstPort int) string {
		cSrc := C.CString(srcIP)
		cDst := C.CString(dstIP)
		defer C.free(unsafe.Pointer(cSrc))
		defer C.free(unsafe.Pointer(cDst))
		res := C.call_resolve_app(C.int(proto), cSrc, C.int(srcPort), cDst, C.int(dstPort))
		if res == nil {
			return ""
		}
		defer C.free(unsafe.Pointer(res))
		return C.GoString(res)
	})

	protect.SetRouteFunc(func(pkg, domain, dstIP string, dstPort int, proto string) protocol.RouteDecision {
		cPkg := C.CString(pkg)
		cDom := C.CString(domain)
		cDst := C.CString(dstIP)
		cPro := C.CString(proto)
		defer C.free(unsafe.Pointer(cPkg))
		defer C.free(unsafe.Pointer(cDom))
		defer C.free(unsafe.Pointer(cDst))
		defer C.free(unsafe.Pointer(cPro))
		res := C.call_select_route(cPkg, cDom, cDst, C.int(dstPort), cPro)
		if res == nil {
			return protocol.RouteDecision{Kind: protocol.RouteBlock}
		}
		defer C.free(unsafe.Pointer(res))
		return protocol.ParseRoute(C.GoString(res))
	})

	protect.SetTelemetrySink(func(jsonBatch string) {
		cBatch := C.CString(jsonBatch)
		defer C.free(unsafe.Pointer(cBatch))
		C.call_telemetry(cBatch)
	})
}

//export AvtoShieldCommand
func AvtoShieldCommand(cmdJSON *C.char) *C.char {
	raw := C.GoString(cmdJSON)
	resp := globalRuntime.Handle([]byte(raw))
	return C.CString(string(resp))
}

//export AvtoShieldFreeString
func AvtoShieldFreeString(p *C.char) {
	if p != nil {
		C.free(unsafe.Pointer(p))
	}
}

func main() {}

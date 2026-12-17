package main

/*
#include <stdint.h>
#include <stdlib.h>

void setProtectCallback(void *callback);
int callProtectCallback(uintptr_t fd);
*/
import "C"

import (
	"unsafe"

	libXray "github.com/xtls/libxray"
)

type androidProtectController struct{}

func (androidProtectController) ProtectFd(fd int) bool {
	return C.callProtectCallback(C.uintptr_t(fd)) != 0
}

func main() {}

//export CGoInvoke
func CGoInvoke(requestJSON *C.char) *C.char {
	return C.CString(libXray.Invoke(C.GoString(requestJSON)))
}

//export CGoFree
func CGoFree(value *C.char) {
	C.free(unsafe.Pointer(value))
}

//export CGoSetProtectCallback
func CGoSetProtectCallback(callback unsafe.Pointer) {
	C.setProtectCallback(callback)
}

//export CGoRegisterDialerController
func CGoRegisterDialerController() {
	libXray.RegisterDialerController(androidProtectController{})
}

//export CGoSetDNS
func CGoSetDNS(server *C.char) *C.char {
	if server == nil {
		return C.CString("DNS server must not be null")
	}
	if err := libXray.SetDNS(androidProtectController{}, C.GoString(server)); err != nil {
		return C.CString(err.Error())
	}
	return nil
}

//export CGoResetDNS
func CGoResetDNS() {
	libXray.ResetDNS()
}

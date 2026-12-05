package main

/*
#include <stdlib.h>
*/
import "C"

//export mishkaUpdateSystemDNS
func mishkaUpdateSystemDNS(cServers *C.char, networkHandle C.longlong) *C.char {
	return guardString(func() string {
		if err := updateSystemDNSCommaList(C.GoString(cServers), int64(networkHandle)); err != nil {
			return "error: " + err.Error()
		}
		return "ok"
	})
}

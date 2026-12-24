package main

/*
#include <stdlib.h>
*/
import "C"

//export mishkaUpdateSystemDNS
func mishkaUpdateSystemDNS(cServers *C.char, networkHandle C.longlong, cInterface, cGateway *C.char) *C.char {
	return guardString(func() string {
		network := physicalNetwork{handle: int64(networkHandle), interfaceName: C.GoString(cInterface), gateway: C.GoString(cGateway)}
		if err := updateSystemDNSCommaList(C.GoString(cServers), network); err != nil {
			return "error: " + err.Error()
		}
		return "ok"
	})
}

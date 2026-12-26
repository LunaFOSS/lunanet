//go:build android || jni

package main

/*
#include <stdlib.h>
#include <jni.h>
void* callback(void* data, int size, int* n);
int store_chunk(const char *id, const char *part, int index, void *data, int size);
*/
import "C"
import (
	"encoding/json"
	"math"
	"unsafe"
)

func platform(query any, result any) error {
	in, err := json.Marshal(query)
	if err != nil {
		return err
	}
	var size C.int
	buf := C.callback(unsafe.Pointer(&in[0]), C.int(len(in)), &size)
	if buf == nil {
		return errOffline
	}
	defer C.free(buf)
	if result == nil {
		return nil
	}
	return json.Unmarshal(C.GoBytes(buf, size), result)
}

// Only internal ASCII identifiers use NewStringUTF. The packet or stream
// bytes go straight from their owned Go buffer to a Java byte array.
func platformChunk(job *chunkWrite) bool {
	if job.index < 0 || job.index > math.MaxInt32 || len(job.data) == 0 || len(job.data) > packetChunk {
		return false
	}
	id, part := C.CString(job.id), C.CString(job.part)
	defer C.free(unsafe.Pointer(id))
	defer C.free(unsafe.Pointer(part))
	return C.store_chunk(id, part, C.int(job.index), unsafe.Pointer(&job.data[0]), C.int(len(job.data))) != 0
}

//export invoke
func invoke(data unsafe.Pointer, size C.int, fd C.int, out *C.int) unsafe.Pointer {
	resp := request(C.GoBytes(data, size), int(fd))
	*out = C.int(len(resp))
	return C.CBytes(resp)
}

//go:build linux

package enginebackup

import (
	"runtime"
	"syscall"
	"unsafe"
)

const (
	xattrMaxSize   = 64 * 1024
	xattrMaxTries  = 4
	xattrNameLimit = 255
)

func listXattrRaw(path string) ([]byte, error) {
	pathPtr, err := syscall.BytePtrFromString(path)
	if err != nil {
		return nil, err
	}
	var buf []byte
	for attempt := 0; attempt < xattrMaxTries; attempt++ {
		size, _, errno := syscall.Syscall(
			syscall.SYS_LLISTXATTR,
			uintptr(unsafe.Pointer(pathPtr)),
			0,
			0,
		)
		runtime.KeepAlive(pathPtr)
		if errno != 0 {
			return nil, errno
		}
		if size == 0 {
			return nil, nil
		}
		if size > xattrMaxSize {
			return nil, syscall.ERANGE
		}
		buf = make([]byte, int(size))
		got, _, errno := syscall.Syscall(
			syscall.SYS_LLISTXATTR,
			uintptr(unsafe.Pointer(pathPtr)),
			uintptr(unsafe.Pointer(&buf[0])),
			uintptr(len(buf)),
		)
		runtime.KeepAlive(pathPtr)
		runtime.KeepAlive(buf)
		if errno != 0 {
			if errno == syscall.ERANGE && attempt+1 < xattrMaxTries {
				continue
			}
			return nil, errno
		}
		return buf[:int(got)], nil
	}
	return nil, syscall.ERANGE
}

func getXattrRaw(path, name string) ([]byte, error) {
	pathPtr, err := syscall.BytePtrFromString(path)
	if err != nil {
		return nil, err
	}
	namePtr, err := syscall.BytePtrFromString(name)
	if err != nil {
		return nil, err
	}
	var buf []byte
	for attempt := 0; attempt < xattrMaxTries; attempt++ {
		size, _, errno := syscall.Syscall6(
			syscall.SYS_LGETXATTR,
			uintptr(unsafe.Pointer(pathPtr)),
			uintptr(unsafe.Pointer(namePtr)),
			0,
			0,
			0,
			0,
		)
		runtime.KeepAlive(pathPtr)
		runtime.KeepAlive(namePtr)
		if errno != 0 {
			return nil, errno
		}
		if size == 0 {
			return []byte{}, nil
		}
		if size > xattrMaxSize {
			return nil, syscall.ERANGE
		}
		buf = make([]byte, int(size))
		got, _, errno := syscall.Syscall6(
			syscall.SYS_LGETXATTR,
			uintptr(unsafe.Pointer(pathPtr)),
			uintptr(unsafe.Pointer(namePtr)),
			uintptr(unsafe.Pointer(&buf[0])),
			uintptr(len(buf)),
			0,
			0,
		)
		runtime.KeepAlive(pathPtr)
		runtime.KeepAlive(namePtr)
		runtime.KeepAlive(buf)
		if errno != 0 {
			if errno == syscall.ERANGE && attempt+1 < xattrMaxTries {
				continue
			}
			return nil, errno
		}
		return buf[:int(got)], nil
	}
	return nil, syscall.ERANGE
}

func setXattrRaw(path, name string, value []byte) error {
	pathPtr, err := syscall.BytePtrFromString(path)
	if err != nil {
		return err
	}
	namePtr, err := syscall.BytePtrFromString(name)
	if err != nil {
		return err
	}
	var valuePtr uintptr
	if len(value) > 0 {
		valuePtr = uintptr(unsafe.Pointer(&value[0]))
	}
	_, _, errno := syscall.Syscall6(
		syscall.SYS_LSETXATTR,
		uintptr(unsafe.Pointer(pathPtr)),
		uintptr(unsafe.Pointer(namePtr)),
		valuePtr,
		uintptr(len(value)),
		0,
		0,
	)
	runtime.KeepAlive(pathPtr)
	runtime.KeepAlive(namePtr)
	runtime.KeepAlive(value)
	if errno != 0 {
		return errno
	}
	return nil
}

func readXattrs(path string) map[string]string {
	raw, err := listXattrRaw(path)
	if err != nil || len(raw) == 0 {
		return nil
	}
	attrs := make(map[string]string)
	for start := 0; start < len(raw); {
		end := start
		for end < len(raw) && raw[end] != 0 {
			end++
		}
		if end == start {
			start++
			continue
		}
		if end-start > xattrNameLimit {
			start = end + 1
			continue
		}
		name := string(raw[start:end])
		start = end + 1
		value, err := getXattrRaw(path, name)
		if err != nil {
			continue
		}
		attrs[name] = string(value)
	}
	if len(attrs) == 0 {
		return nil
	}
	return attrs
}

func writeXattrs(path string, attrs map[string]string) {
	for name, value := range attrs {
		if name == "" {
			continue
		}
		// Filesystems without xattr support, symlinks, or restrictive
		// SELinux labels must not make the whole restore fail.
		_ = setXattrRaw(path, name, []byte(value))
	}
}

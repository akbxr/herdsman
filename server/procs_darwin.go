package main

// Which processes a process started, and which files it has open, straight
// from the system: what ps and lsof do too, but as programs of their own
// they take 20 to 40 ms of a CPU each time, and the chat asks every other
// second. proc_info(2) is what libproc is made of; its numbers and layouts
// (sys/proc_info.h) have been the same since macOS 10.5.

import (
	"bytes"
	"encoding/binary"
	"syscall"
	"unsafe"
)

const (
	procListPids  = 1 // PROC_INFO_CALL_LISTPIDS
	procPidInfo   = 2 // PROC_INFO_CALL_PIDINFO
	procPidFdInfo = 3 // PROC_INFO_CALL_PIDFDINFO

	procPpidOnly    = 6 // PROC_PPID_ONLY
	procPidListFds  = 1 // PROC_PIDLISTFDS
	procFdVnodePath = 2 // PROC_PIDFDVNODEPATHINFO
	procFdIsVnode   = 1 // PROX_FDTYPE_VNODE

	vnodePathSize = 1200 // struct vnode_fdinfowithpath
	vnodePathAt   = 176  // its vip_path
)

func procInfo(call, pid, flavor, arg int, buf []byte) (int, error) {
	n, _, e := syscall.Syscall6(syscall.SYS_PROC_INFO, uintptr(call), uintptr(pid), uintptr(flavor), uintptr(arg),
		uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)))
	if e != 0 {
		return 0, e
	}
	return int(n), nil
}

// childPids: the processes pid started that still run.
func childPids(pid int) ([]int, error) {
	buf := make([]byte, 4<<10)
	for {
		n, err := procInfo(procListPids, procPpidOnly, pid, 0, buf)
		if err != nil {
			return nil, err
		}
		if n >= len(buf) && len(buf) < 1<<20 {
			buf = make([]byte, 4*len(buf)) // there may be more
			continue
		}
		var out []int
		for i := 0; i+4 <= n; i += 4 {
			if p := int(binary.NativeEndian.Uint32(buf[i:])); p > 0 {
				out = append(out, p)
			}
		}
		return out, nil
	}
}

// openFiles: the paths of the files pid has open.
func openFiles(pid int) ([]string, error) {
	fds := make([]byte, 8<<10)
	var n int
	for {
		var err error
		if n, err = procInfo(procPidInfo, pid, procPidListFds, 0, fds); err != nil {
			return nil, err
		}
		if n < len(fds) || len(fds) >= 1<<20 {
			break
		}
		fds = make([]byte, 4*len(fds))
	}
	var out []string
	info := make([]byte, vnodePathSize)
	for i := 0; i+8 <= n; i += 8 { // struct proc_fdinfo: the fd, its type
		if binary.NativeEndian.Uint32(fds[i+4:]) != procFdIsVnode {
			continue
		}
		fd := int(binary.NativeEndian.Uint32(fds[i:]))
		if m, err := procInfo(procPidFdInfo, pid, procFdVnodePath, fd, info); err != nil || m < vnodePathSize {
			continue // closed since
		}
		p := info[vnodePathAt:]
		if end := bytes.IndexByte(p, 0); end > 0 {
			out = append(out, string(p[:end]))
		}
	}
	return out, nil
}

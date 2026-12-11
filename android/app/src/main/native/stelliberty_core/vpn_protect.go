package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/component/dialer"
	"golang.org/x/sys/unix"
)

const (
	vpnProtectRequest = 1
	vpnProtectTimeout = 3 * time.Second
)

var vpnProtectSocketPath atomic.Value

//export stellibertySetVpnProtectSocket
func stellibertySetVpnProtectSocket(path *C.char) {
	vpnProtectSocketPath.Store(C.GoString(path))
}

func installVPNProtection(path string) error {
	fd, err := unix.Socket(unix.AF_INET, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return err
	}
	defer unix.Close(fd)
	if err := requestVPNProtection(path, fd); err != nil {
		return err
	}
	vpnProtectSocketPath.Store(path)
	dialer.SocketProtectionHook = protectVPNSocket
	return nil
}

func protectVPNSocket(_ string, address string, conn syscall.RawConn) error {
	path, _ := vpnProtectSocketPath.Load().(string)
	if path == "" {
		return nil
	}
	if addr, err := netip.ParseAddrPort(address); err == nil && addr.Addr().Unmap().IsLoopback() {
		return nil
	}
	var protectErr error
	if err := conn.Control(func(fd uintptr) {
		protectErr = requestVPNProtection(path, int(fd))
	}); err != nil {
		return err
	}
	if protectErr != nil {
		return fmt.Errorf("protect VPN socket: %w", protectErr)
	}
	return nil
}

func requestVPNProtection(path string, fd int) error {
	deadline := time.Now().Add(vpnProtectTimeout)
	client := net.Dialer{Deadline: deadline}
	conn, err := client.Dial("unix", path)
	if err != nil {
		return err
	}
	defer conn.Close()
	if err = conn.SetDeadline(deadline); err != nil {
		return err
	}
	if _, _, err = conn.(*net.UnixConn).WriteMsgUnix([]byte{vpnProtectRequest}, unix.UnixRights(fd), nil); err != nil {
		return err
	}
	var reply [1]byte
	if _, err = io.ReadFull(conn, reply[:]); err != nil {
		return err
	}
	if reply[0] != vpnProtectRequest {
		return errors.New("VpnService rejected socket protection")
	}
	return nil
}

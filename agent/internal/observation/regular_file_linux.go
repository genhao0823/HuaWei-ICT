//go:build linux

package observation

import (
	"os"
	"syscall"
)

// openRegularFile 非阻塞打开同一 fd，避免无 writer 的 FIFO 卡住启动或退出。
func openRegularFile(path string) (*os.File, os.FileInfo, error) {
	fd, err := syscall.Open(path, syscall.O_RDONLY|syscall.O_NONBLOCK|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, nil, err
	}
	return validateRegularFile(os.NewFile(uintptr(fd), path))
}

//go:build !linux

package observation

import "os"

// openRegularFile 校验已打开对象的实际类型；Linux 另有避免 FIFO 阻塞的实现。
func openRegularFile(path string) (*os.File, os.FileInfo, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, nil, err
	}
	return validateRegularFile(file)
}

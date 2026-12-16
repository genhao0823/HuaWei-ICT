package observation

import (
	"fmt"
	"os"
)

// validateRegularFile 校验已打开 fd 的实际类型，关闭无效对象并交回同一文件身份。
func validateRegularFile(file *os.File) (*os.File, os.FileInfo, error) {
	info, err := file.Stat()
	if err != nil {
		_ = file.Close()
		return nil, nil, err
	}
	if !info.Mode().IsRegular() {
		_ = file.Close()
		return nil, nil, fmt.Errorf("observation source is not a regular file: %s", file.Name())
	}
	return file, info, nil
}

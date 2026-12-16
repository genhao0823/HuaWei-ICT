//go:build linux

package observation

import (
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"
)

// TestRegularFileRejectsFIFOWithoutBlocking 给异常路径保留 writer 释放手段和有界等待。
func TestRegularFileRejectsFIFOWithoutBlocking(t *testing.T) {
	path := filepath.Join(t.TempDir(), "observation.fifo")
	if err := syscall.Mkfifo(path, 0o600); err != nil {
		t.Fatal(err)
	}
	result := make(chan error, 1)
	go func() {
		_, err := readFileAtMost(path, manifestBytes)
		result <- err
	}()
	select {
	case err := <-result:
		if err == nil {
			t.Fatal("FIFO 不应被作为普通文件采集")
		}
	case <-time.After(time.Second):
		// 即便是回归导致阻塞，也先打开 writer 释放 goroutine，再报告失败。
		writer, openErr := os.OpenFile(path, os.O_WRONLY, 0)
		if openErr == nil {
			_ = writer.Close()
			<-result
		}
		t.Fatalf("读取 FIFO 未在一秒内返回；writer 释放错误：%v", openErr)
	}
}

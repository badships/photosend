package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"strings"
)

var runOpenFinderCmd = func(path string) error {
	if runtime.GOOS != "darwin" {
		return errors.ErrUnsupported
	}
	return exec.Command("open", path).Run()
}

func openInFinder(path string) error {
	target := strings.TrimSpace(path)
	if target == "" {
		return errors.New("folder path must not be empty")
	}
	if err := os.MkdirAll(target, 0o755); err != nil {
		return fmt.Errorf("create folder %q: %w", target, err)
	}
	return runOpenFinderCmd(target)
}

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/metacubex/mihomo/component/age"

	"mishka_core/overrides"
)

// age 订阅在磁盘上保持密文，变换只能作用于解密后的明文；没有 age 头的内容原样返回。
func decryptConfig(configBytes []byte, ageSecretKey string) ([]byte, error) {
	var keys []string
	if key := strings.TrimSpace(ageSecretKey); key != "" {
		keys = append(keys, key)
	}
	plain, err := age.DecryptBytes(configBytes, keys...)
	if err != nil {
		return nil, fmt.Errorf("decrypt config: %w", err)
	}
	return plain, nil
}

func applyTransformFile(configBytes []byte, transformPath, ageSecretKey string) ([]byte, error) {
	dir := filepath.Dir(transformPath)
	transform, err := overrides.LoadTransform(transformPath)
	if err != nil {
		return nil, err
	}
	for i, spec := range transform.Overrides {
		expected := filepath.Join(dir, fmt.Sprintf("script-%d", i))
		if spec.Path != expected {
			return nil, fmt.Errorf("override %d outside request snapshot", i)
		}
	}
	plain, err := decryptConfig(configBytes, ageSecretKey)
	if err != nil {
		return nil, err
	}
	return transform.Apply(plain)
}

// transformPath 为空时只解密，不套变换。
func readTransformedConfig(workDir, transformPath, ageSecretKey string) ([]byte, error) {
	raw, err := os.ReadFile(filepath.Join(workDir, "config.yaml"))
	if err != nil {
		return nil, fmt.Errorf("read config: %w", err)
	}
	if transformPath == "" {
		return decryptConfig(raw, ageSecretKey)
	}
	if transformPath != filepath.Join(workDir, ".mishka", "transform.json") {
		return nil, fmt.Errorf("transform outside request snapshot")
	}
	return applyTransformFile(raw, transformPath, ageSecretKey)
}

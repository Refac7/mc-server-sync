package util

import (
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	"fmt"
	"io"
	"os"
	"strings"
)

// FileHashes 包含文件的多种校验摘要
type FileHashes struct {
	Sha256      string
	Sha1        string
	Sha512      string
	Fingerprint uint32
}

// CheckFileSHA256 计算文件的SHA256的值
//
//   - file 传入文件路径
//
// 返回文件的SHA256摘要
func CheckFileSHA256(filepath string) (string, error) {
	// 打开文件
	file, e := os.Open(filepath)
	if e != nil {
		return "", e
	}
	defer func() {
		_ = file.Close()
	}()
	// 校验SHA256
	hashChecker := sha256.New()
	// 计算摘要
	_, e = io.Copy(hashChecker, file)
	if e != nil {
		return "", e
	}
	return strings.ToLower(fmt.Sprintf("%x", hashChecker.Sum(nil))), e
}

// CheckFileHashes 在单次读取中计算文件的 SHA256、SHA1、SHA512 以及 CurseForge MurmurHash2 指纹
func CheckFileHashes(filepath string) (*FileHashes, error) {
	data, err := os.ReadFile(filepath)
	if err != nil {
		return nil, err
	}

	sum256 := sha256.Sum256(data)
	sum1 := sha1.Sum(data)
	sum512 := sha512.Sum512(data)

	return &FileHashes{
		Sha256:      strings.ToLower(fmt.Sprintf("%x", sum256)),
		Sha1:        strings.ToLower(fmt.Sprintf("%x", sum1)),
		Sha512:      strings.ToLower(fmt.Sprintf("%x", sum512)),
		Fingerprint: ComputeCurseForgeFingerprint(data),
	}, nil
}

// ComputeCurseForgeFingerprint 计算 CurseForge 使用的 MurmurHash2 指纹 (seed=1，忽略空白字节 0x09/0x0a/0x0d/0x20)
func ComputeCurseForgeFingerprint(data []byte) uint32 {
	const (
		m uint32 = 0x5bd1e995
		r uint32 = 24
	)

	normalizedLen := uint32(0)
	for _, b := range data {
		if !isCurseForgeWhitespace(b) {
			normalizedLen++
		}
	}

	h := uint32(1) ^ normalizedLen
	var chunk uint32
	var shift uint32

	for _, b := range data {
		if isCurseForgeWhitespace(b) {
			continue
		}
		chunk |= uint32(b) << shift
		shift += 8
		if shift == 32 {
			chunk *= m
			chunk ^= chunk >> r
			chunk *= m

			h *= m
			h ^= chunk

			chunk = 0
			shift = 0
		}
	}

	if shift > 0 {
		h ^= chunk
		h *= m
	}

	h ^= h >> 13
	h *= m
	h ^= h >> 15
	return h
}

func isCurseForgeWhitespace(b byte) bool {
	return b == 9 || b == 10 || b == 13 || b == 32
}
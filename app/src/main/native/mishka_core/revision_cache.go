package main

import "C"

import (
	"errors"
	"time"

	"github.com/metacubex/bbolt"
)

func invalidCache(err error) bool {
	return errors.Is(err, bbolt.ErrInvalid) || errors.Is(err, bbolt.ErrChecksum) || errors.Is(err, bbolt.ErrVersionMismatch)
}

// destination 是尚未发布的旧会话缓存副本；按 provider 名和来源合并额度，保留 fake-IP 等运行状态。
func mergeSubscriptionInfo(seed, destination string) error {
	options := bbolt.Options{ReadOnly: true, Timeout: time.Second}
	from, err := bbolt.Open(seed, 0600, &options)
	if invalidCache(err) {
		return nil
	}
	if err != nil {
		return err
	}
	defer from.Close()
	return from.View(func(tx *bbolt.Tx) error {
		key := []byte("subscriptioninfo")
		info := tx.Bucket(key)
		if info == nil {
			return nil
		}
		to, err := bbolt.Open(destination, 0600, &bbolt.Options{Timeout: time.Second})
		if invalidCache(err) {
			return tx.CopyFile(destination, 0600)
		}
		if err != nil {
			return err
		}
		defer to.Close()
		return to.Update(func(out *bbolt.Tx) error {
			bucket, err := out.CreateBucketIfNotExists(key)
			if err != nil {
				return err
			}
			return info.ForEach(bucket.Put)
		})
	})
}

//export mishkaMergeSubscriptionInfo
func mishkaMergeSubscriptionInfo(seed, destination *C.char) *C.char {
	return guardString(func() string {
		if err := mergeSubscriptionInfo(C.GoString(seed), C.GoString(destination)); err != nil {
			return "error: merge provider quota: " + err.Error()
		}
		return "ok"
	})
}

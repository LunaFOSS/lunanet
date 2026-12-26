//go:build !android && !jni

package main

func platform(any, any) error { return errOffline }

func platformChunk(*chunkWrite) bool { return false }

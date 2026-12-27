//go:build !darwin

package main

import "errors"

// Elsewhere ps and lsof are asked (chat.go).

func childPids(int) ([]int, error)    { return nil, errors.ErrUnsupported }
func openFiles(int) ([]string, error) { return nil, errors.ErrUnsupported }

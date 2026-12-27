package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

// A process's children and open files, asked of the system, are what ps and
// lsof say.
func TestProcs(t *testing.T) {
	dir := mustEval(t, t.TempDir())
	p := filepath.Join(dir, "session.jsonl")
	if err := os.WriteFile(p, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	// A wrapper whose child holds the file open.
	cmd := exec.Command("sh", "-c", `sh -c 'exec 7<"$0"; sleep 30; :' "$0"; :`, p)
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		for _, pid := range pidTree(cmd.Process.Pid) {
			if pr, err := os.FindProcess(pid); err == nil {
				pr.Kill()
			}
		}
		cmd.Wait()
	}()
	var tree []int
	for i := 0; i < 100 && len(tree) < 3; i++ {
		time.Sleep(20 * time.Millisecond)
		tree = pidTree(cmd.Process.Pid)
	}
	if len(tree) != 3 || tree[0] != cmd.Process.Pid {
		t.Fatalf("tree of %d: %v", cmd.Process.Pid, tree)
	}
	if ps := psChildren(); !slices.Contains(ps[tree[0]], tree[1]) || !slices.Contains(ps[tree[1]], tree[2]) {
		t.Errorf("ps has no such tree: %v", tree)
	}
	if got := openFile(tree, dir); got != p {
		t.Errorf("open file %q, want %q", got, p)
	}
	if got := openFile(tree[:1], dir); got != "" {
		t.Errorf("the wrapper has no transcript open, got %q", got)
	}
	if got := openFile(tree, dir+"/other"); got != "" {
		t.Errorf("nothing open there, got %q", got)
	}
}

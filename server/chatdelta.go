package main

// A chat that changed is mostly the chat the phone has already: one more
// tool call on the last item, or a new item at the end and one gone at the
// start of the page. The phone says which version it has (?version=), the
// server remembers what the items of the versions it gave out were, and
// sends only those that differ:
//
//	"delta": {"base": "<the phone's version>", "skip": 1, "count": 120, "at": [118, 119]}
//	"items": [<item 118>, <item 119>]
//
// The new page has count items: item at[i] is items[i], and every other
// item n is item n+skip of the page the phone has. (skip is negative when
// older items came in front.) A version not remembered, or mostly other
// items, gets the whole page, without delta.

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"hash/fnv"
	"sync"
)

type chatDelta struct {
	Base  string `json:"base"`
	Skip  int    `json:"skip"`
	Count int    `json:"count"`
	At    []int  `json:"at"`
}

// itemKey stands for an item as it was sent: which one, and what was in it.
type itemKey struct{ id, sum uint64 }

func itemKeys(items []ChatItem) []itemKey {
	keys := make([]itemKey, len(items))
	for i := range items {
		h := fnv.New64a()
		h.Write([]byte(items[i].ID))
		keys[i].id = h.Sum64()
		b, _ := json.Marshal(&items[i])
		h.Reset()
		h.Write(b)
		keys[i].sum = h.Sum64()
	}
	return keys
}

// pageSum names a page: whose conversation, how much of it, and its items.
func pageSum(agent, path string, limit int, start bool, keys []itemKey) string {
	b := fmt.Appendf(nil, "%s\x00%s\x00%d %v\x00", agent, path, limit, start)
	for _, k := range keys {
		b = binary.LittleEndian.AppendUint64(b, k.id)
		b = binary.LittleEndian.AppendUint64(b, k.sum)
	}
	return sumBytes(b)
}

// The items of the versions given out: the last few of each chat open.
const pastItems = 200_000 // 16 bytes each

var past = struct {
	sync.Mutex
	pages *lru // the items' part of a version -> []itemKey
}{pages: newLRU(pastItems)}

func rememberPage(version string, keys []itemKey) {
	past.Lock()
	defer past.Unlock()
	if _, ok := past.pages.get(version); !ok {
		past.pages.add(version, keys, int64(len(keys)+1))
	}
}

func pageOf(version string) ([]itemKey, bool) {
	past.Lock()
	defer past.Unlock()
	v, ok := past.pages.get(version)
	if !ok {
		return nil, false
	}
	return v.([]itemKey), true
}

// deltaOf: how to make the page now from the page before; nil when sending
// it whole is as good.
func deltaOf(before, now []itemKey) *chatDelta {
	d := &chatDelta{Skip: skipOf(before, now), Count: len(now), At: []int{}}
	for i, k := range now {
		if j := i + d.Skip; j < 0 || j >= len(before) || before[j] != k {
			d.At = append(d.At, i)
		}
	}
	if len(now) == 0 || len(d.At) > len(now)*3/4 {
		return nil
	}
	return d
}

// skipOf: how far the items moved up, by the newest one in both pages.
// Any answer is right (an item that isn't where it is looked for is sent),
// this one sends the least.
func skipOf(before, now []itemKey) int {
	at := make(map[uint64]int, len(before))
	for j, k := range before {
		at[k.id] = j
	}
	for i := len(now) - 1; i >= 0; i-- {
		if j, ok := at[now[i].id]; ok {
			return j - i
		}
	}
	return 0
}

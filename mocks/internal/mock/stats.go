package mock

import "sync"

type Stats struct {
	mu                      sync.Mutex
	RouteCounts             map[string]int64    `json:"routeCounts"`
	TimelineAlbumIDs        map[string]int64    `json:"timelineAlbumIds"`
	AllItemsTags            map[string][]string `json:"allItemsTags"`
	BytesSent               int64               `json:"bytesSent"`
	ActiveDownloads         int64               `json:"activeDownloads"`
	PeakConcurrentDownloads int64               `json:"peakConcurrentDownloads"`
	UnexpectedRequests      int64               `json:"unexpectedRequests"`
	Notifications           int64               `json:"notifications"`
	PushActiveConnections   int64               `json:"pushActiveConnections"`
	PushCBinds              int64               `json:"pushCBinds"`
	PushEventsSent          int64               `json:"pushEventsSent"`
}

func NewStats() *Stats {
	return &Stats{RouteCounts: map[string]int64{}, TimelineAlbumIDs: map[string]int64{}, AllItemsTags: map[string][]string{}}
}

func (s *Stats) Reset() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.RouteCounts = map[string]int64{}
	s.TimelineAlbumIDs = map[string]int64{}
	s.AllItemsTags = map[string][]string{}
	s.BytesSent = 0
	s.ActiveDownloads = 0
	s.PeakConcurrentDownloads = 0
	s.UnexpectedRequests = 0
	s.Notifications = 0
	s.PushActiveConnections = 0
	s.PushCBinds = 0
	s.PushEventsSent = 0
}

func (s *Stats) RecordRoute(path string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.RouteCounts[path]++
}

func (s *Stats) RecordTimeline(albumID string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.TimelineAlbumIDs[albumID]++
}

// RecordAllItems 记录一次 /gallery/allitems 请求的 groupId 与入参 tag，用于断言位点推进
func (s *Stats) RecordAllItems(groupID, tag string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.AllItemsTags[groupID] = append(s.AllItemsTags[groupID], tag)
}

func (s *Stats) Unexpected() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.UnexpectedRequests++
}

func (s *Stats) Notify() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.Notifications++
}

func (s *Stats) SetPushActiveConnections(count int64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.PushActiveConnections = count
}

func (s *Stats) RecordPushCBind() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.PushCBinds++
}

func (s *Stats) RecordPushEvent() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.PushEventsSent++
}

func (s *Stats) BeginDownload() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.ActiveDownloads++
	if s.ActiveDownloads > s.PeakConcurrentDownloads {
		s.PeakConcurrentDownloads = s.ActiveDownloads
	}
}

func (s *Stats) EndDownload(bytes int64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.ActiveDownloads--
	s.BytesSent += bytes
}

func (s *Stats) Snapshot() map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	routes := make(map[string]int64, len(s.RouteCounts))
	for key, value := range s.RouteCounts {
		routes[key] = value
	}
	timelines := make(map[string]int64, len(s.TimelineAlbumIDs))
	for key, value := range s.TimelineAlbumIDs {
		timelines[key] = value
	}
	allItemsTags := make(map[string][]string, len(s.AllItemsTags))
	for key, value := range s.AllItemsTags {
		allItemsTags[key] = append([]string(nil), value...)
	}
	return map[string]any{
		"routeCounts":             routes,
		"timelineAlbumIds":        timelines,
		"allItemsTags":            allItemsTags,
		"bytesSent":               s.BytesSent,
		"activeDownloads":         s.ActiveDownloads,
		"peakConcurrentDownloads": s.PeakConcurrentDownloads,
		"unexpectedRequests":      s.UnexpectedRequests,
		"notifications":           s.Notifications,
		"pushActiveConnections":   s.PushActiveConnections,
		"pushCBinds":              s.PushCBinds,
		"pushEventsSent":          s.PushEventsSent,
	}
}

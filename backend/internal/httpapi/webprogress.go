package httpapi

import "net/http"

type webProgrammeReply struct {
	ProgrammeID      string  `json:"programmeId"`
	DaysDone         []int64 `json:"daysDone"` // ascending
	UpdatedAtEpochMs int64   `json:"updatedAtEpochMs"`
}

type webProgressReply struct {
	Programmes []webProgrammeReply `json:"programmes"`
}

// webProgress takes no parameters, and ignores any.
func (a *api) webProgress(r *http.Request, userID string) (response, error) {
	stored, err := a.services.Web.Progress.GetProgress(r.Context(), userID)
	if err != nil {
		return response{}, unavailable(err)
	}
	reply := webProgressReply{make([]webProgrammeReply, len(stored))}
	for i, p := range stored {
		reply.Programmes[i] = webProgrammeReply{p.ID, p.DaysDone, p.UpdatedAtEpochMs}
	}
	return response{http.StatusOK, reply}, nil
}

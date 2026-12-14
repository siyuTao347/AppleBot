package com.example.AppleBot.memory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record DreamResult(
        @JsonProperty("summary_text") String summaryText,
        @JsonProperty("active_note_ids") List<Long> activeNoteIds,
        @JsonProperty("superseded_note_ids") List<Long> supersededNoteIds,
        @JsonProperty("noise_note_ids") List<Long> noiseNoteIds,
        @JsonProperty("conflict_resolutions") List<ConflictResolution>
        conflictResolutions) {

    public DreamResult {
        summaryText = summaryText == null ? "" : summaryText;
        activeNoteIds = activeNoteIds == null ? List.of() :
                List.copyOf(activeNoteIds);
        supersededNoteIds = supersededNoteIds == null ? List.of() :
                List.copyOf(supersededNoteIds);
        noiseNoteIds = noiseNoteIds == null ? List.of() :
                List.copyOf(noiseNoteIds);
        conflictResolutions = conflictResolutions == null ? List.of() :
                List.copyOf(conflictResolutions);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConflictResolution(
            String dimension,
            @JsonProperty("old_value") String oldValue,
            @JsonProperty("new_value") String newValue,
            String reason) {}
}

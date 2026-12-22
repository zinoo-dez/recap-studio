pub mod copyright;
pub mod edl;
pub mod error;
pub mod ffi;
pub mod subtitle;

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::copyright::{CopyrightSafeConfig, plan_copyright_safe_cuts};
    use super::edl::{
        BoundsPolicy, GeminiEdlDocument, GeminiEdlSegment, TtsSegmentTiming, align_edl_with_tts,
        validate_edl,
    };
    use super::error::RecapCoreError;
    use super::ffi::{BuildRenderPlanRequest, RenderPlan, build_render_plan_json};
    use super::subtitle::{
        AspectRatio, SubtitleConfig, SubtitleFormat, build_subtitles, format_ass_time,
        format_srt_time, wrap_unicode_text,
    };

    fn sample_doc() -> GeminiEdlDocument {
        GeminiEdlDocument {
            schema_version: "1.0".to_string(),
            language: "my".to_string(),
            title: "ညနက်သန်းခေါင် လျှို့ဝှက်ချက်".to_string(),
            total_source_duration_ms: 14_400_000, // 4-hour 4K movie
            segments: vec![
                GeminiEdlSegment {
                    sequence_index: 2,
                    source_start_ms: 300_000,
                    source_end_ms: 315_000,
                    narration_text: "အဲဒီအချိန်မှာပဲ သူ့နောက်ကျောကနေ ခြေသံတစ်ခု ကြားလိုက်ရပါတယ်။"
                        .to_string(),
                    emotion_tone: "suspense".to_string(),
                    scene_summary: "Footsteps behind protagonist".to_string(),
                },
                GeminiEdlSegment {
                    sequence_index: 1,
                    source_start_ms: 120_000,
                    source_end_ms: 132_000,
                    narration_text: "ဇာတ်လမ်းအစမှာ အဓိကဇာတ်ကောင်ဟာ စွန့်ပစ်ဂိုဒေါင်ထဲ ဝင်လာပါတယ်။"
                        .to_string(),
                    emotion_tone: "dramatic".to_string(),
                    scene_summary: "Warehouse entry".to_string(),
                },
            ],
        }
    }

    fn sample_timings() -> Vec<TtsSegmentTiming> {
        vec![
            TtsSegmentTiming {
                sequence_index: 1,
                tts_duration_ms: 12_400,
                audio_ref: "seg_0001.aac".to_string(),
            },
            TtsSegmentTiming {
                sequence_index: 2,
                tts_duration_ms: 9_600,
                audio_ref: "seg_0002.aac".to_string(),
            },
        ]
    }

    #[test]
    fn validates_and_sorts_segments_and_clamps_overflowing_end() {
        let mut doc = sample_doc();
        doc.segments[0].source_end_ms = doc.total_source_duration_ms + 5000;

        let validated = validate_edl(&doc, BoundsPolicy::ClampEnd).unwrap();
        assert_eq!(validated.segments[0].sequence_index, 1);
        assert_eq!(validated.segments[1].sequence_index, 2);
        assert_eq!(
            validated.segments[1].source_end_ms,
            doc.total_source_duration_ms
        );

        let strict_err = validate_edl(&doc, BoundsPolicy::Strict).unwrap_err();
        assert!(matches!(strict_err, RecapCoreError::SegmentOutOfBounds { .. }));
    }

    #[test]
    fn rejects_invalid_schema_and_missing_tts() {
        let mut doc = sample_doc();
        doc.schema_version = "2.0".to_string();
        assert_eq!(
            validate_edl(&doc, BoundsPolicy::ClampEnd).unwrap_err(),
            RecapCoreError::UnsupportedSchemaVersion("2.0".to_string())
        );

        let doc = sample_doc();
        let err = align_edl_with_tts(&doc, &sample_timings()[..1], BoundsPolicy::ClampEnd)
            .unwrap_err();
        assert_eq!(err, RecapCoreError::MissingTtsTiming { sequence_index: 2 });
    }

    #[test]
    fn splits_long_segments_into_copyright_safe_cuts_with_zero_drift() {
        let timeline =
            align_edl_with_tts(&sample_doc(), &sample_timings(), BoundsPolicy::ClampEnd).unwrap();
        assert_eq!(timeline.total_output_duration_ms, 22_000);

        let cfg = CopyrightSafeConfig {
            max_clip_ms: 4_000,
            ..Default::default()
        };
        let clips = plan_copyright_safe_cuts(&timeline, &cfg).unwrap();

        // 12_400ms -> 4 cuts (<= 4000ms each); 9_600ms -> 3 cuts (<= 4000ms each)
        assert_eq!(clips.len(), 7);
        for clip in &clips {
            let dur = clip.output_end_ms - clip.output_start_ms;
            assert!(dur <= 4_000, "clip exceeded max_clip_ms: {dur}ms");
            assert!(dur > 0);
        }

        // Exact cumulative output duration invariant (zero A/V sync drift)
        assert_eq!(clips.first().unwrap().output_start_ms, 0);
        assert_eq!(
            clips.last().unwrap().output_end_ms,
            timeline.total_output_duration_ms
        );

        // Alternating horizontal flip
        assert!(!clips[0].horizontal_flip);
        assert!(clips[1].horizontal_flip);
        assert!(!clips[2].horizontal_flip);
    }

    #[test]
    fn rejects_out_of_range_copyright_config() {
        let timeline =
            align_edl_with_tts(&sample_doc(), &sample_timings(), BoundsPolicy::ClampEnd).unwrap();
        let bad_cfg = CopyrightSafeConfig {
            max_clip_ms: 500,
            ..Default::default()
        };
        assert_eq!(
            plan_copyright_safe_cuts(&timeline, &bad_cfg).unwrap_err(),
            RecapCoreError::InvalidMaxClipMs(500)
        );
    }

    #[test]
    fn wraps_myanmar_unicode_without_breaking_graphemes_and_escapes_ass_injection() {
        let myanmar = "မြန်မာစကားပြေ စာကြောင်းရှည်ကြီးတစ်ခုကို ဘယ်တော့မှ စာလုံးပေါင်းမပျက်အောင် ဖြတ်တောက်ပေးပါမယ်။";
        let lines = wrap_unicode_text(myanmar, 20);
        assert!(lines.len() >= 2);
        // Rejoining wrapped lines preserves valid UTF-8 and all non-space graphemes
        assert!(lines.iter().all(|l| !l.is_empty()));

        let mut doc = sample_doc();
        doc.segments[1].narration_text = "{\\an8}Malicious {tag} မြန်မာစာ".to_string();
        let timeline = align_edl_with_tts(&doc, &sample_timings(), BoundsPolicy::ClampEnd).unwrap();

        let ass = build_subtitles(
            &timeline,
            &SubtitleConfig {
                format: SubtitleFormat::Ass,
                aspect_ratio: AspectRatio::Portrait9x16,
                ..Default::default()
            },
        )
        .unwrap();

        assert!(ass.contains("PlayResX: 1080"));
        assert!(ass.contains("PlayResY: 1920"));
        assert!(ass.contains("Noto Sans Myanmar"));
        // Verify ASS tag injection was neutralized
        assert!(!ass.contains("{\\an8}"));
        assert!(ass.contains("(\\\\an8)Malicious (tag) မြန်မာစာ"));

        let srt = build_subtitles(
            &timeline,
            &SubtitleConfig {
                format: SubtitleFormat::Srt,
                ..Default::default()
            },
        )
        .unwrap();
        assert!(srt.contains("00:00:00,000 --> 00:00:12,400"));
        assert_eq!(format_srt_time(3_661_005), "01:01:01,005");
        assert_eq!(format_ass_time(3_661_250), "1:01:01.25");
    }

    #[test]
    fn ffi_json_roundtrip_builds_complete_render_plan() {
        let req = BuildRenderPlanRequest {
            edl: sample_doc(),
            tts_timings: sample_timings(),
            bounds_policy: BoundsPolicy::ClampEnd,
            copyright_config: CopyrightSafeConfig::default(),
            subtitle_config: SubtitleConfig::default(),
        };
        let req_json = serde_json::to_string(&req).unwrap();
        let resp_json = build_render_plan_json(&req_json).unwrap();
        let plan: RenderPlan = serde_json::from_str(&resp_json).unwrap();

        assert_eq!(plan.timeline.segments.len(), 2);
        assert_eq!(plan.render_clips.len(), 7);
        assert!(plan.subtitle_content.contains("[Events]"));
    }

    #[test]
    fn rejects_empty_segments_invalid_ranges_and_malformed_ffi_json() {
        // 1. Empty segments rejected
        let mut empty_doc = sample_doc();
        empty_doc.segments.clear();
        assert!(matches!(
            validate_edl(&empty_doc, BoundsPolicy::ClampEnd),
            Err(RecapCoreError::EmptySegments)
        ));

        // 2. Inverted range (source_end_ms <= source_start_ms) rejected
        let mut inverted = sample_doc();
        inverted.segments[0].source_start_ms = 50_000;
        inverted.segments[0].source_end_ms = 50_000;
        assert!(matches!(
            validate_edl(&inverted, BoundsPolicy::ClampEnd),
            Err(RecapCoreError::InvalidSegmentBounds { .. })
        ));

        // 3. Zero source duration & empty narration rejected
        let mut zero_dur = sample_doc();
        zero_dur.total_source_duration_ms = 0;
        assert_eq!(
            validate_edl(&zero_dur, BoundsPolicy::ClampEnd).unwrap_err(),
            RecapCoreError::InvalidSourceDuration
        );

        let mut blank_narration = sample_doc();
        blank_narration.segments[1].narration_text = "   ".to_string();
        assert_eq!(
            validate_edl(&blank_narration, BoundsPolicy::ClampEnd).unwrap_err(),
            RecapCoreError::EmptyNarration { sequence_index: 1 }
        );

        // 4. Malformed JSON across FFI boundary returns clean parse error (no panic)
        let ffi_err = build_render_plan_json("{bad json").unwrap_err();
        assert!(matches!(ffi_err, RecapCoreError::JsonError(_)));
    }

    #[test]
    fn builds_vtt_subtitles_and_preserves_myanmar_virama_clusters() {
        let timeline =
            align_edl_with_tts(&sample_doc(), &sample_timings(), BoundsPolicy::ClampEnd).unwrap();
        let vtt = build_subtitles(
            &timeline,
            &SubtitleConfig {
                format: SubtitleFormat::Vtt,
                aspect_ratio: AspectRatio::Landscape16x9,
                ..Default::default()
            },
        )
        .unwrap();
        assert!(vtt.starts_with("WEBVTT"));
        assert!(vtt.contains("00:00:00.000 --> 00:00:12.400"));

        // Myanmar stacked consonant + virama (U+1039) must never be split mid-cluster
        let stacked = "စက္ကန့်ပိုင်းအတွင်း ပြဿနာတစ်ခု ဖြစ်ပွားခဲ့ပါတယ်။";
        let wrapped = wrap_unicode_text(stacked, 12);
        let rejoined = wrapped.join(" ");
        assert!(rejoined.contains("စက္ကန့်"));
        assert!(rejoined.contains("ပြဿနာ"));
    }
}

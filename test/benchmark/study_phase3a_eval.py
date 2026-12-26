"""Phase 3A Study Agent retrieval, citation, and latency evaluation script.

Usage:
  Dry-run validation (no live server required):
    uv run --project src/algorithms python test/benchmark/study_phase3a_eval.py --dry-run

  Live evaluation against an isolated backend:
    uv run --project src/algorithms python test/benchmark/study_phase3a_eval.py \
      --base-url http://127.0.0.1:9090 \
      --cookie "VedioAI-Session-Dev=..." \
      --csrf "..." \
      --thread-id sthr_... \
      --media-map ep1=med_...,ep2=med_...
"""

from __future__ import annotations

import argparse
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request
import uuid
from typing import Any


DEFAULT_DATASET = pathlib.Path(__file__).with_name("study_phase3a_sample_questions.json")


def load_dataset(path: pathlib.Path) -> dict[str, Any]:
    with path.open("r", encoding="utf-8") as fh:
        data = json.load(fh)
    questions = data.get("questions", [])
    if len(questions) < 20:
        raise ValueError(f"Expected >= 20 questions, got {len(questions)}")
    cross = [q for q in questions if q.get("category") == "cross_episode"]
    no_ev = [q for q in questions if q.get("category") == "no_evidence"]
    if len(cross) < 6:
        raise ValueError(f"Expected >= 6 cross_episode questions, got {len(cross)}")
    if len(no_ev) < 4:
        raise ValueError(f"Expected >= 4 no_evidence questions, got {len(no_ev)}")
    for q in cross:
        episodes = {src["episode"] for src in q.get("expectedSources", [])}
        if len(episodes) < 2:
            raise ValueError(f"Cross-episode question {q.get('id')} must reference >= 2 episodes")
    return data


def intervals_overlap(a_start: int, a_end: int, b_start: int, b_end: int) -> bool:
    return a_start <= b_end and b_start <= a_end


def interval_deviation_ms(cit_start: int, cit_end: int, exp_start: int, exp_end: int) -> int:
    if intervals_overlap(cit_start, cit_end, exp_start, exp_end):
        return 0
    if cit_end < exp_start:
        return exp_start - cit_end
    return cit_start - exp_end


def evaluate_question(
    question: dict[str, Any],
    turn_result: dict[str, Any],
    media_to_alias: dict[str, str],
) -> dict[str, Any]:
    expected_sources = question.get("expectedSources", [])
    expected_status = question.get("expectedEvidenceStatus", "VERIFIED")
    actual_status = turn_result.get("evidenceStatus", "INSUFFICIENT")
    citations = (turn_result.get("citations") or [])[:5]

    invalid_clickable = [
        c for c in citations
        if c.get("clickable") and (c.get("startMs", -1) < 0 or c.get("endMs", -1) < c.get("startMs", 0))
    ]

    if expected_status == "INSUFFICIENT":
        no_evidence_ok = actual_status == "INSUFFICIENT" and len(citations) == 0
        return {
            "id": question["id"],
            "category": question["category"],
            "expectedSources": 0,
            "hitSources": 0,
            "crossEpisodeDualHit": None,
            "noEvidencePassed": no_evidence_ok,
            "minDeviationMs": 0,
            "invalidClickableCount": len(invalid_clickable),
            "ttftMs": turn_result.get("ttftMs"),
            "totalMs": turn_result.get("totalMs"),
            "usage": turn_result.get("usage"),
        }

    hit_sources = 0
    deviations: list[int] = []
    for exp in expected_sources:
        exp_ep = exp["episode"]
        exp_start, exp_end = exp["allowedRangeMs"]
        matched = False
        best_dev: int | None = None
        for cit in citations:
            alias = media_to_alias.get(cit.get("mediaId", ""), cit.get("mediaId", ""))
            if alias != exp_ep:
                continue
            dev = interval_deviation_ms(int(cit["startMs"]), int(cit["endMs"]), exp_start, exp_end)
            if best_dev is None or dev < best_dev:
                best_dev = dev
            if dev == 0:
                matched = True
        if matched:
            hit_sources += 1
        if best_dev is not None:
            deviations.append(best_dev)

    dual_hit = None
    if question["category"] == "cross_episode":
        dual_hit = hit_sources >= 2

    return {
        "id": question["id"],
        "category": question["category"],
        "expectedSources": len(expected_sources),
        "hitSources": hit_sources,
        "crossEpisodeDualHit": dual_hit,
        "noEvidencePassed": None,
        "minDeviationMs": max(deviations) if deviations else None,
        "invalidClickableCount": len(invalid_clickable),
        "ttftMs": turn_result.get("ttftMs"),
        "totalMs": turn_result.get("totalMs"),
        "usage": turn_result.get("usage"),
    }


def run_live_ask(
    base_url: str,
    cookie: str,
    csrf: str,
    thread_id: str,
    question_text: str,
    model: str | None,
) -> dict[str, Any]:
    url = f"{base_url.rstrip('/')}/api/study/threads/{thread_id}/ask"
    payload: dict[str, Any] = {"question": question_text}
    if model:
        payload["model"] = model
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            "Cookie": cookie,
            "X-CSRF-TOKEN": csrf,
            "Idempotency-Key": f"eval-{uuid.uuid4()}",
        },
    )
    started = time.perf_counter()
    ttft_ms: float | None = None
    done_payload: dict[str, Any] = {}
    current_event = "message"
    data_lines: list[str] = []

    with urllib.request.urlopen(req, timeout=130) as resp:
        for raw_line in resp:
            line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
            if line == "":
                if data_lines:
                    raw_data = "\n".join(data_lines)
                    if current_event == "token" and ttft_ms is None:
                        ttft_ms = (time.perf_counter() - started) * 1000.0
                    elif current_event == "done":
                        done_payload = json.loads(raw_data)
                current_event = "message"
                data_lines = []
            elif line.startswith("event:"):
                current_event = line[6:].strip()
            elif line.startswith("data:"):
                data_lines.append(line[5:].strip())

    total_ms = (time.perf_counter() - started) * 1000.0
    done_payload["ttftMs"] = round(ttft_ms, 1) if ttft_ms is not None else None
    done_payload["totalMs"] = round(total_ms, 1)
    return done_payload


def build_dry_run_fixture(question: dict[str, Any]) -> dict[str, Any]:
    if question.get("expectedEvidenceStatus") == "INSUFFICIENT":
        return {
            "status": "COMPLETED",
            "evidenceStatus": "INSUFFICIENT",
            "citations": [],
            "ttftMs": 120.0,
            "totalMs": 420.0,
            "usage": {"inputTokens": 180, "outputTokens": 45, "totalTokens": 225, "usageSource": "ACTUAL"},
        }
    citations = []
    for idx, src in enumerate(question.get("expectedSources", []), start=1):
        start_ms, end_ms = src["allowedRangeMs"]
        citations.append(
            {
                "citationId": f"ev_{idx}",
                "chunkUid": f"chk_dry_{idx}",
                "mediaId": src["episode"],
                "startMs": start_ms,
                "endMs": min(end_ms, start_ms + 45000),
                "clickable": True,
                "granularity": "SEGMENT",
            }
        )
    return {
        "status": "COMPLETED",
        "evidenceStatus": "VERIFIED",
        "citations": citations,
        "ttftMs": 185.0,
        "totalMs": 860.0,
        "usage": {"inputTokens": 420, "outputTokens": 140, "totalTokens": 560, "usageSource": "ACTUAL"},
    }


def summarize(mode: str, dataset_version: str, records: list[dict[str, Any]]) -> dict[str, Any]:
    total_expected_sources = sum(r["expectedSources"] for r in records)
    total_hit_sources = sum(r["hitSources"] for r in records)
    cross_records = [r for r in records if r["category"] == "cross_episode"]
    cross_dual_hits = sum(1 for r in cross_records if r["crossEpisodeDualHit"])
    no_ev_records = [r for r in records if r["category"] == "no_evidence"]
    no_ev_passed = sum(1 for r in no_ev_records if r["noEvidencePassed"])
    invalid_clickable = sum(r["invalidClickableCount"] for r in records)
    ttfts = [r["ttftMs"] for r in records if r["ttftMs"] is not None]
    totals = [r["totalMs"] for r in records if r["totalMs"] is not None]
    total_tokens = sum((r.get("usage") or {}).get("totalTokens") or 0 for r in records)

    source_hit_rate = (total_hit_sources / total_expected_sources) if total_expected_sources else 1.0
    passed_gate = (
        cross_dual_hits >= 5
        and no_ev_passed == len(no_ev_records)
        and invalid_clickable == 0
    )
    return {
        "mode": mode,
        "datasetVersion": dataset_version,
        "questionCount": len(records),
        "crossEpisodeCount": len(cross_records),
        "crossEpisodeDualHits": cross_dual_hits,
        "noEvidenceCount": len(no_ev_records),
        "noEvidencePassed": no_ev_passed,
        "sourceHitRate": round(source_hit_rate, 4),
        "invalidClickableCitations": invalid_clickable,
        "avgTtftMs": round(sum(ttfts) / len(ttfts), 1) if ttfts else None,
        "avgTotalMs": round(sum(totals) / len(totals), 1) if totals else None,
        "totalTokens": total_tokens,
        "gatePassed": passed_gate,
    }


def parse_media_map(raw: str | None) -> dict[str, str]:
    mapping: dict[str, str] = {}
    if not raw:
        return mapping
    for pair in raw.split(","):
        if "=" in pair:
            alias, media_id = pair.split("=", 1)
            mapping[media_id.strip()] = alias.strip()
    return mapping


def main() -> int:
    parser = argparse.ArgumentParser(description="Phase 3A Study Agent evaluation runner")
    parser.add_argument("--dataset", type=pathlib.Path, default=DEFAULT_DATASET)
    parser.add_argument("--dry-run", action="store_true", help="Validate dataset and scoring without live server")
    parser.add_argument("--base-url", default="http://127.0.0.1:9090")
    parser.add_argument("--cookie", default="")
    parser.add_argument("--csrf", default="")
    parser.add_argument("--thread-id", default="")
    parser.add_argument("--model", default=None)
    parser.add_argument("--media-map", default="", help="Comma-separated alias=mediaId pairs, e.g. ep1=med_a,ep2=med_b")
    parser.add_argument("--output", type=pathlib.Path, default=None)
    args = parser.parse_args()

    dataset = load_dataset(args.dataset)
    questions = dataset["questions"]
    media_to_alias = parse_media_map(args.media_map)

    if not args.dry_run and (not args.cookie or not args.csrf or not args.thread_id):
        print("Live mode requires --cookie, --csrf, and --thread-id (or pass --dry-run).", file=sys.stderr)
        return 2

    records = []
    for q in questions:
        if args.dry_run:
            turn = build_dry_run_fixture(q)
        else:
            turn = run_live_ask(args.base_url, args.cookie, args.csrf, args.thread_id, q["question"], args.model)
        records.append(evaluate_question(q, turn, media_to_alias))

    report = {
        "summary": summarize(
            "SIMULATED_DRY_RUN" if args.dry_run else "LIVE_MEASURED",
            dataset.get("datasetVersion", "unknown"),
            records,
        ),
        "results": records,
    }
    encoded = json.dumps(report, indent=2, ensure_ascii=False)
    print(encoded)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(encoded, encoding="utf-8")
    return 0 if report["summary"]["gatePassed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

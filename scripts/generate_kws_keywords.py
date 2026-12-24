#!/usr/bin/env python3
"""Generate sherpa-onnx BPE keywords files for EchoControl from the bundled bpe.model."""

import sys
from pathlib import Path

try:
    import sentencepiece as spm
except ImportError as exc:
    raise SystemExit("sentencepiece is required: pip install sentencepiece") from exc

SINGLE_COMMANDS = ["begin", "pause", "plus", "minus", "silence", "exit"]
ECHO_PHRASES = [f"echo {cmd}" for cmd in SINGLE_COMMANDS] + ["echo"]

BOOST_SCORE = "2.0"
TRIGGER_THRESHOLD = "0.15"


def load_token_set(tokens_path: Path) -> set[str]:
    tokens: set[str] = set()
    for line in tokens_path.read_text(encoding="utf-8").splitlines():
        parts = line.strip().split()
        if parts:
            tokens.add(parts[0])
    return tokens


def encode_phrase(sp: spm.SentencePieceProcessor, phrase: str, valid_tokens: set[str]) -> str:
    # Try uppercase first (GigaSpeech BPE vocabulary is uppercase), fall back to lowercase.
    pieces = sp.encode(phrase.upper(), out_type=str)
    if not all(p in valid_tokens for p in pieces):
        alt = sp.encode(phrase.lower(), out_type=str)
        if all(p in valid_tokens for p in alt):
            pieces = alt
    missing = [p for p in pieces if p not in valid_tokens]
    if missing:
        raise ValueError(f"Tokens missing from tokens.txt for '{phrase}': {missing} (all={pieces})")
    label = phrase.lower().replace(" ", "_")
    return f"{' '.join(pieces)} :{BOOST_SCORE} #{TRIGGER_THRESHOLD} @{label}"


def write_keywords(sp: spm.SentencePieceProcessor, valid_tokens: set[str], phrases: list[str], out_path: Path) -> None:
    lines = [encode_phrase(sp, phrase, valid_tokens) for phrase in phrases]
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"Wrote {out_path}:")
    for phrase, line in zip(phrases, lines):
        print(f"  {phrase!r:14s} -> {line}")


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit(f"Usage: {sys.argv[0]} <model-dir>")

    model_dir = Path(sys.argv[1])
    bpe_path = model_dir / "bpe.model"
    tokens_path = model_dir / "tokens.txt"
    if not bpe_path.is_file() or not tokens_path.is_file():
        raise SystemExit(f"Expected bpe.model and tokens.txt inside {model_dir}")

    sp = spm.SentencePieceProcessor(model_file=str(bpe_path))
    valid_tokens = load_token_set(tokens_path)

    write_keywords(sp, valid_tokens, SINGLE_COMMANDS, model_dir / "keywords_single.txt")
    write_keywords(sp, valid_tokens, ECHO_PHRASES, model_dir / "keywords_echo.txt")


if __name__ == "__main__":
    main()

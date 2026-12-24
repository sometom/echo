#!/usr/bin/env python3
"""Generate sherpa-onnx BPE keywords files with Hebrew-accent spelling variants for EchoControl."""

import sys
from pathlib import Path

try:
    import sentencepiece as spm
except ImportError as exc:
    raise SystemExit("sentencepiece is required: pip install sentencepiece") from exc

# Canonical command -> list of phonetic/accent variants (canonical word first).
COMMAND_VARIANTS: dict[str, list[str]] = {
    "begin": ["begin", "be gin", "big in", "beegan"],
    "pause": ["pause", "paws", "poz", "poss"],
    "plus": ["plus", "plas", "pluss"],
    "minus": ["minus", "my nus", "min us", "mainus"],
    "silence": ["silence", "si lence", "sai lence", "sailens"],
    "exit": ["exit", "ex it", "ek sit", "eg zit"],
}

PREFIX_VARIANTS: list[str] = ["echo", "eko", "ecko"]

BOOST_SCORE = "2.0"
TRIGGER_THRESHOLD = "0.15"


def load_token_set(tokens_path: Path) -> set[str]:
    tokens: set[str] = set()
    for line in tokens_path.read_text(encoding="utf-8").splitlines():
        parts = line.strip().split()
        if parts:
            tokens.add(parts[0])
    return tokens


def encode_tokens(sp: spm.SentencePieceProcessor, phrase: str, valid_tokens: set[str]) -> list[str] | None:
    pieces = sp.encode(phrase.upper(), out_type=str)
    if all(p in valid_tokens for p in pieces):
        return pieces
    alt = sp.encode(phrase.lower(), out_type=str)
    if all(p in valid_tokens for p in alt):
        return alt
    return None


def build_lines(
    sp: spm.SentencePieceProcessor,
    valid_tokens: set[str],
    entries: list[tuple[str, str]],
) -> list[str]:
    seen_token_keys: set[str] = set()
    lines: list[str] = []
    for phrase, label in entries:
        pieces = encode_tokens(sp, phrase, valid_tokens)
        if pieces is None:
            if phrase == label.replace("echo_", ""):
                raise ValueError(f"Canonical command '{phrase}' could not be tokenized against tokens.txt")
            print(f"  Skipping variant {phrase!r} (tokens missing in tokens.txt)")
            continue
        token_key = " ".join(pieces)
        if token_key in seen_token_keys:
            continue
        seen_token_keys.add(token_key)
        line = f"{token_key} :{BOOST_SCORE} #{TRIGGER_THRESHOLD} @{label}"
        lines.append(line)
        print(f"  {phrase!r:16s} -> {line}")
    return lines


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

    single_entries: list[tuple[str, str]] = []
    echo_entries: list[tuple[str, str]] = []

    for canonical, variants in COMMAND_VARIANTS.items():
        for variant in variants:
            single_entries.append((variant, canonical))
        # Echo phrases: canonical prefix with top variants, plus alternate prefix with canonical word.
        for variant in variants[:2]:
            echo_entries.append((f"echo {variant}", f"echo_{canonical}"))
        for prefix in PREFIX_VARIANTS[1:]:
            echo_entries.append((f"{prefix} {canonical}", f"echo_{canonical}"))
        # Standalone 2nd-word entries let Sherpa detect the command after resetting its stream on "echo".
        # CommandParser strictly ignores these unless the 2.5s echo window is open.
        for variant in variants[:2]:
            echo_entries.append((variant, canonical))

    for prefix in PREFIX_VARIANTS:
        echo_entries.append((prefix, "echo"))

    print(f"Generating {model_dir / 'keywords_single.txt'}:")
    single_lines = build_lines(sp, valid_tokens, single_entries)
    (model_dir / "keywords_single.txt").write_text("\n".join(single_lines) + "\n", encoding="utf-8")

    print(f"Generating {model_dir / 'keywords_echo.txt'}:")
    echo_lines = build_lines(sp, valid_tokens, echo_entries)
    (model_dir / "keywords_echo.txt").write_text("\n".join(echo_lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()

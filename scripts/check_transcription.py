"""Opt-in E2B smoke check with public test audio and a matching sherpa-onnx-offline binary."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile


def download(url, target):
    subprocess.run(["curl", "--retry", "3", "-fsSL", url, "-o", str(target)], check=True)


def check(binary, entry, folder):
    paths = {}
    for role, item in entry["files"].items():
        target = folder / (role + Path(item["path"]).suffix)
        base = f"https://huggingface.co/{item['repo']}/resolve/{item['revision']}"
        download(f"{base}/{item['path']}", target)
        with target.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if target.stat().st_size != item["bytes"] or digest != item["sha256"]:
            raise ValueError(f"{target.name} failed integrity checks")
        paths[role] = target
    args = [binary, "--num-threads=4", "--provider=cpu", f"--tokens={paths['tokens']}"]
    if entry["adapter"] == "sherpa-cohere-v2":
        args += [f"--cohere-transcribe-{role}={paths[role]}" for role in ("encoder", "decoder")]
        args.append(f"--cohere-transcribe-language={entry['language']}")
        audio = ["en_us-1671__row_000110.wav", "fr_fr-1735__row_000425.wav"]
    else:
        args += [f"--{role}={paths[role]}" for role in ("encoder", "decoder", "joiner")]
        audio = ["0.wav"]
    for name in audio:
        wav = folder / name
        download(f"{base}/test_wavs/{name}", wav)
        run = subprocess.run([*args, str(wav)], capture_output=True, text=True, timeout=180)
        if run.returncode:
            print(run.stderr[-1500:])
            run.check_returncode()
        transcript = json.loads(run.stdout)["text"].strip()
        if not transcript:
            raise ValueError(f"No non-empty transcript for {name}")
        print(entry["title"], name, transcript, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--fixtures", type=Path, help="Retain verified inputs for the Kotlin JNI test in a new directory")
    args = parser.parse_args()
    catalog = Path(__file__).resolve().parents[1] / "app/src/main/assets/model-catalog.json"
    models = {entry["id"]: entry for entry in json.loads(catalog.read_text())["models"]}
    for slug in ("tinyasr-en", "cohere-transcribe-2-nano"):
        if args.fixtures:
            directory = args.fixtures / slug
            directory.mkdir(parents=True)
            check(args.binary.resolve(), models[slug], directory)
        else:
            with tempfile.TemporaryDirectory() as temp:
                check(args.binary.resolve(), models[slug], Path(temp))

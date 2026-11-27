"""Clone a voice straight from the phone's recordings (.dtdata) or from an audio file.

    .venv\\Scripts\\python.exe -m apps.clone_voice "D:\\work\\audio\\Mia.dtdata"
    .venv\\Scripts\\python.exe -m apps.clone_voice "D:\\work\\audio\\phuc anh.m4a" --name "Phúc-Anh"

Several sources can be given at once (one --name per source, in order). For each one it makes:

- the v3 Turbo voice, saved like a voice of the Voice Cloning tab, so it is in every voice list of
  the Windows app the next time the app starts;
- the v3 Nano voice: ``<name>.dtvoice`` for the phone (Voices → From a file), and the same voice in
  the Windows app's list for the Nano model.

Up to six 8-second stretches of the recordings are tried, with and without noise removal, and the
clone that sounds most like all the recordings together is kept (``apps.voice_lab``). Nano is
enrolled from the real recording and from the Turbo clone's reading, and the closer one is kept.
Run it with the Windows app closed: it loads the Turbo model.
"""
import argparse
import json
import shutil
import tempfile
import zipfile
from pathlib import Path

import numpy as np
import soundfile as sf

from apps import finetune_studio as ft
from apps import phone_voice, user_voices, voice_lab

GAP = 0.35  # seconds of silence put between two takes


def recordings(source: Path, work: Path) -> tuple:
    """(voice name stored in the source or its file name, one wav holding all its speech)."""
    name = source.stem
    clips = []
    if source.suffix.lower() in (".dtdata", ".zip"):
        with zipfile.ZipFile(source) as archive:
            data = json.loads(archive.read("dataset.json").decode("utf-8"))
            if data.get("format") != "doc-truyen-dataset":
                raise ValueError(f"{source.name}: không phải file .dtdata của app điện thoại.")
            name = data.get("voice") or name
            for n, take in enumerate(data.get("takes", [])):
                file = Path(str(take.get("file", ""))).name
                if file not in archive.namelist():
                    continue
                target = work / f"take-{n}{Path(file).suffix}"
                target.write_bytes(archive.read(file))
                clips.append(ft.load_audio(target))
    else:
        clips.append(ft.load_audio(source))
    if not clips:
        raise ValueError(f"{source.name}: không có bản thu nào.")
    rate = clips[0][1]
    if any(r != rate for _, r in clips):
        raise ValueError(f"{source.name}: các bản thu có tần số lấy mẫu khác nhau.")
    parts = []
    for wav, _ in clips:
        parts += [np.asarray(wav, np.float32).reshape(-1), np.zeros(int(GAP * rate), np.float32)]
    whole = work / "all.wav"
    sf.write(str(whole), np.concatenate(parts[:-1]), rate)
    return " ".join(str(name).split()), whole


def save_nano_for_windows(name: str, speaker, style, description: str) -> Path:
    """Add the voice to the list the Windows app loads for the Nano model (``user_voices``' file format)."""
    path = user_voices.voices_home() / "user_voices_v3_nano.json"
    data = {"meta": {"note": "VieNeu v3 nano voices saved from the Gradio app"}, "presets": {}}
    if path.is_file():
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except Exception:  # noqa: BLE001
            pass
    data.setdefault("presets", {})[name] = {
        "description": description, "gender": "",
        "speaker_emb": [round(float(x), 6) for x in speaker],
        "style": np.asarray(style, np.float32).round(5).tolist()}
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    return path


def clone(tts, source, name=None, out_dir=None, report=print) -> dict:
    source = Path(source)
    out = Path(out_dir or phone_voice.PHONE_VOICES)
    out.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="vieneu-clone-"))
    stored, whole = recordings(source, work)
    name = " ".join((name or stored).split())
    seconds = sf.info(str(whole)).duration
    report(f"== {name}: {seconds:.0f} giây thu âm ({source.name})")
    description = f"Nhân bản từ {source.name}"

    # Turbo: the stretch whose clone is most like the whole recording.
    ranked = voice_lab.compare(tts, str(whole), work / "lab", count=6, both_denoise=True, report=report)
    for rank, r in enumerate(ranked, 1):
        report("   " + voice_lab.label(rank, r))
    best = ranked[0]
    user_voices.save_user_voice(tts, name, best["clip"], denoise=best["denoise"], description=description)
    turbo_sample = out / f"{phone_voice.safe_file_name(name)} - Turbo.wav"
    shutil.copyfile(best["sample"], turbo_sample)
    report(f"✅ Turbo: đã lưu giọng “{name}” (độ giống {best['similarity']:.2f}). Nghe thử: {turbo_sample}")

    # Nano: enrolled from the real recording (raw / denoised) and from the Turbo clone's reading.
    engine = tts.engine
    target = engine.extract_speaker_emb(str(work / "lab" / "whole.wav"))
    nano = phone_voice.load_nano(report)
    tried = []
    for label, audio, denoise in (("bản thu thật", best["clip"], False),
                                  ("bản thu thật, khử nhiễu", best["clip"], True),
                                  ("bản đọc của giọng Turbo", best["sample"], False)):
        try:
            speaker, style = phone_voice.enrol(nano, audio, denoise)
            sample = work / f"nano-{len(tried)}.wav"
            phone_voice.read_check(nano, speaker, style, sample)
            score = voice_lab.cosine(engine.extract_speaker_emb(str(sample)), target)
        except Exception as e:  # noqa: BLE001
            report(f"   Nano từ {label}: lỗi ({e})")
            continue
        report(f"   Nano từ {label}: độ giống {score:.2f}")
        tried.append((score, label, speaker, style, sample))
    if not tried:
        raise RuntimeError("Không tạo được giọng Nano.")
    score, label, speaker, style, sample = max(tried, key=lambda t: t[0])
    file = phone_voice.pack(name, speaker, style, sample, out, description)
    nano_sample = out / f"{phone_voice.safe_file_name(name)} - Nano.wav"
    shutil.copyfile(sample, nano_sample)
    save_nano_for_windows(name, speaker, style, description)
    report(f"✅ Nano: {file} (từ {label}, độ giống {score:.2f}). Nghe thử: {nano_sample}")
    return {"name": name, "turbo": best["similarity"], "nano": score, "file": str(file)}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("sources", nargs="+", help=".dtdata files from the phone app, or audio files")
    parser.add_argument("--name", action="append", default=[], help="voice name (default: the one in the file); one per source")
    parser.add_argument("--out", default=None, help=f"folder for the .dtvoice files and samples (default: {phone_voice.PHONE_VOICES})")
    args = parser.parse_args()
    if len(args.name) > len(args.sources):
        parser.error("more --name than sources")
    for s in args.sources:
        if not Path(s).is_file():
            parser.error(f"không thấy file: {s}")
    from apps.book_batch import load_turbo
    tts = load_turbo()
    for i, source in enumerate(args.sources):
        clone(tts, source, args.name[i] if i < len(args.name) else None, args.out)


if __name__ == "__main__":
    main()

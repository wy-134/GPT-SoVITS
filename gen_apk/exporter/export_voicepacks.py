#!/usr/bin/env python3
"""
Export per-voice TorchScript models suitable for offline Android inference.

Goal (Scheme B):
- No server; inference runs fully on device.
- Avoid shipping SSL/BERT/SV models to Android when possible by precomputing:
  - prompt semantic tokens (prompts)
  - speaker embedding (sv_emb)
  - reference phones (ref_seq)
  - reference spectrogram (refer)

This exporter runs on desktop and produces one `.pt` per voice, plus an `index.json`.

Notes:
- This is v2Pro/v2ProPlus oriented (32000 Hz output).
- Current implementation focuses on Japanese texts (BERT features are zeros).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import torch
import torchaudio


REPO_ROOT = Path(__file__).resolve().parents[2]
# Make `text` / `AR` / `module` imports (expected by GPT-SoVITS) resolvable.
sys.path.insert(0, str(REPO_ROOT))
sys.path.insert(0, str(REPO_ROOT / "GPT_SoVITS"))


@dataclass(frozen=True)
class ReferenceCfg:
    ref_id: str
    display_name: str
    ref_audio: Path
    ref_text: Path


@dataclass(frozen=True)
class VoiceCfg:
    voice_id: str
    display_name: str
    gpt_model: Path
    sovits_model: Path
    references: list[ReferenceCfg]
    default_reference: str


class VoicePack(torch.nn.Module):
    def __init__(
        self,
        *,
        t2s: torch.nn.Module,
        vits: torch.nn.Module,
    ):
        super().__init__()
        self.t2s = t2s
        self.vits = vits

    def forward(
        self,
        text_seq: torch.Tensor,
        text_bert: torch.Tensor,
        prompts: torch.Tensor,
        ref_seq: torch.Tensor,
        refer: torch.Tensor,
        sv_emb: torch.Tensor,
        top_k: torch.Tensor,
    ) -> torch.Tensor:
        # text_seq: int64 [1, text_len]
        # text_bert: float32 [text_len, 1024] (Japanese mode: pass zeros from caller)
        # prompts: int64 [1, prompt_len]
        # ref_seq: int64 [1, ref_len]
        # refer: float32 [1, n_fft/2+1, refer_frames]
        # sv_emb: float32 [emb_dim]
        # top_k: int64 [1]
        ref_bert = torch.zeros((ref_seq.shape[1], 1024), dtype=torch.float32, device=text_bert.device)
        pred_semantic = self.t2s(prompts, ref_seq, text_seq, ref_bert, text_bert, top_k)
        return self.vits.vq_model(pred_semantic, text_seq, refer, speed=1.0, sv_emb=sv_emb)[0, 0]


class ReferencePack(torch.nn.Module):
    def __init__(
        self,
        *,
        prompts: torch.Tensor,
        ref_seq: torch.Tensor,
        refer: torch.Tensor,
        sv_emb: torch.Tensor,
    ):
        super().__init__()
        self.register_buffer("prompts", prompts)
        self.register_buffer("ref_seq", ref_seq)
        self.register_buffer("refer", refer)
        self.register_buffer("sv_emb", sv_emb)

    def forward(self) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        return self.prompts, self.ref_seq, self.refer, self.sv_emb


def _load_json(path: Path) -> dict[str, Any]:
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


def _resolve(p: str) -> Path:
    return (REPO_ROOT / p).resolve()


def _read_text_file(path: Path) -> str:
    return path.read_text(encoding="utf-8").strip()


def _load_ref_audio_mono(path: Path, target_sr: int) -> torch.Tensor:
    wav, sr = torchaudio.load(str(path))
    if wav.shape[0] == 2:
        wav = wav.mean(0, keepdim=True)
    if sr != target_sr:
        wav = torchaudio.functional.resample(wav, sr, target_sr)
    # match upstream scaling expectations
    maxx = wav.abs().max()
    if maxx > 1:
        wav = wav / min(2.0, float(maxx))
    return wav.contiguous()


def _phones_to_ids_japanese(text: str) -> list[int]:
    # Avoid importing inference_webui (loads a huge BERT). For ja, we only need pyopenjtalk-based g2p.
    from text.cleaner import clean_text
    from text import cleaned_text_to_sequence

    phones, _word2ph, _norm = clean_text(text, "ja", version="v2")
    return cleaned_text_to_sequence(phones, version="v2")


def _safe_ref_suffix(ref_id: str) -> str:
    s = re.sub(r"[^A-Za-z0-9._-]", "_", ref_id.strip())
    return s or "default"


def _to_repo_rel(path: Path) -> str:
    try:
        return str(path.resolve().relative_to(REPO_ROOT)).replace("\\", "/")
    except Exception:
        return str(path.resolve())


def _build_voice_cfgs(cfg_json: dict[str, Any]) -> tuple[str, str, list[VoiceCfg]]:
    model_version = str(cfg_json.get("model_version", "v2ProPlus"))
    language = str(cfg_json.get("language", "ja"))
    voices = []
    for v in cfg_json.get("voices", []):
        refs: list[ReferenceCfg] = []
        refs_json = v.get("references", None)
        if refs_json:
            for idx, ref in enumerate(refs_json):
                refs.append(
                    ReferenceCfg(
                        ref_id=str(ref.get("id", f"ref{idx + 1}")),
                        display_name=str(ref.get("display_name", f"参考 {idx + 1}")),
                        ref_audio=_resolve(ref["ref_audio"]),
                        ref_text=_resolve(ref["ref_text"]),
                    )
                )
        else:
            # Backward compatible schema (single ref_audio/ref_text).
            refs.append(
                ReferenceCfg(
                    ref_id="default",
                    display_name="默认参考",
                    ref_audio=_resolve(v["ref_audio"]),
                    ref_text=_resolve(v["ref_text"]),
                )
            )
        default_ref = str(v.get("default_reference", refs[0].ref_id))
        if default_ref not in {r.ref_id for r in refs}:
            default_ref = refs[0].ref_id

        voices.append(
            VoiceCfg(
                voice_id=str(v["id"]),
                display_name=str(v.get("display_name", v["id"])),
                gpt_model=_resolve(v["gpt_model"]),
                sovits_model=_resolve(v["sovits_model"]),
                references=refs,
                default_reference=default_ref,
            )
        )
    return model_version, language, voices


def export_one_voice(
    voice: VoiceCfg,
    *,
    out_dir: Path,
    model_version: str,
    device: str,
    top_k: int,
) -> dict[str, Any]:
    # Import heavy parts lazily so argument parsing stays fast.
    from GPT_SoVITS.AR.models.t2s_lightning_module import Text2SemanticLightningModule
    import GPT_SoVITS.export_torch_script as ets
    from GPT_SoVITS.export_torch_script import T2SModel, VitsModel, ExportERes2NetV2
    from GPT_SoVITS.export_torch_script import SSLModel  # uses chinese-hubert-base

    out_dir.mkdir(parents=True, exist_ok=True)
    # Clean stale artifacts from previous export modes (e.g. model_*.pt).
    for stale in out_dir.glob("model_*.pt"):
        stale.unlink(missing_ok=True)
    for stale in out_dir.glob("ref_*.pt"):
        stale.unlink(missing_ok=True)

    dev = torch.device(device)
    is_half = False  # CPU-friendly; Android will run float32.

    # Load SoVITS (v2Pro/v2ProPlus wrapper with ref-audio spectrogram inside).
    vits = VitsModel(str(voice.sovits_model), version=model_version, is_half=is_half, device=str(dev)).to(dev)
    vits.eval()
    # Synthesis sample rate is fixed by the SoVITS config (typically 32000 for v2Pro+).
    sr = int(vits.hps.data.sampling_rate)

    # Load GPT and build TorchScript-able T2S.
    dict_s1 = torch.load(str(voice.gpt_model), map_location="cpu", weights_only=False)
    config = dict_s1["config"]
    config["model"]["dropout"] = float(config["model"]["dropout"])
    raw_t2s = Text2SemanticLightningModule(config, "voicepack", is_train=False)
    raw_t2s.load_state_dict(dict_s1["weight"])
    raw_t2s.eval()
    t2s_m = T2SModel(raw_t2s).to(dev)
    t2s_m.eval()
    t2s = torch.jit.script(t2s_m)

    # Speaker embedding net (used by v2Pro/v2ProPlus) is large; we precompute sv_emb per reference.
    if ets.sv_cn_model is None:
        ets.init_sv_cn(device=str(dev), is_half=is_half)
    sv_model = ExportERes2NetV2(ets.sv_cn_model).to(dev)
    sv_model.eval()

    # SSL model for semantic prompt extraction.
    ssl = SSLModel().to(dev)
    ssl.eval()

    model_file = "model.pt"
    model_path = out_dir / model_file
    shared_pack = VoicePack(t2s=t2s, vits=vits).eval()
    shared_model_exported = False

    references_meta: list[dict[str, Any]] = []
    for idx, ref in enumerate(voice.references):
        print(f"[{voice.voice_id}] exporting reference {idx + 1}/{len(voice.references)}: {ref.ref_id}")

        # Ref audio @16k for SSL/SV.
        ref_audio_16k = _load_ref_audio_mono(ref.ref_audio, 16000).to(dev)
        with torch.no_grad():
            ssl_content = ssl(ref_audio_16k)
            codes = vits.vq_model.extract_latent(ssl_content)
            prompts = codes[0, 0].unsqueeze(0).to(torch.long)
            sv_emb = sv_model(ref_audio_16k).detach().to(dtype=torch.float32).contiguous()

        # Ref audio @SoVITS sample rate for spectrogram.
        ref_audio_sr = _load_ref_audio_mono(ref.ref_audio, sr).to(dev, dtype=torch.float32)
        with torch.no_grad():
            refer = ets.spectrogram_torch(
                vits.hann_window,
                ref_audio_sr,
                int(vits.hps.data.filter_length),
                int(vits.hps.data.sampling_rate),
                int(vits.hps.data.hop_length),
                int(vits.hps.data.win_length),
                center=False,
            ).to(dtype=torch.float32)

        # Ref text -> phone ids (Japanese).
        ref_text = _read_text_file(ref.ref_text)
        ref_seq_ids = _phones_to_ids_japanese(ref_text)
        ref_seq = torch.tensor([ref_seq_ids], dtype=torch.long, device=dev).contiguous()

        suffix = _safe_ref_suffix(ref.ref_id)
        ref_file = f"ref_{suffix}.pt"
        ref_path = out_dir / ref_file

        with torch.no_grad():
            if not shared_model_exported:
                # Export the shared base model once per role.
                try:
                    scripted = torch.jit.script(shared_pack)
                    scripted = torch.jit.freeze(scripted)
                    scripted.save(str(model_path))
                except Exception as e:
                    print(
                        f"WARNING: torch.jit.script failed for {voice.voice_id}/base, "
                        f"falling back to trace. Reason: {e}"
                    )
                    example_text_ids = _phones_to_ids_japanese("テストです。")
                    example_text_seq = torch.tensor([example_text_ids], dtype=torch.long, device=dev)
                    example_text_bert = torch.zeros((example_text_seq.shape[1], 1024), dtype=torch.float32, device=dev)
                    example_top_k = torch.tensor([int(top_k)], dtype=torch.long, device=dev)
                    traced = torch.jit.trace(
                        shared_pack,
                        example_inputs=(
                            example_text_seq,
                            example_text_bert,
                            prompts,
                            ref_seq,
                            refer,
                            sv_emb,
                            example_top_k,
                        ),
                    )
                    traced = torch.jit.freeze(traced)
                    traced.save(str(model_path))
                shared_model_exported = True

            ref_pack = ReferencePack(
                prompts=prompts.to(device=dev),
                ref_seq=ref_seq,
                refer=refer.to(device=dev),
                sv_emb=sv_emb.to(device=dev),
            ).eval()
            ref_script = torch.jit.script(ref_pack)
            ref_script = torch.jit.freeze(ref_script)
            ref_script.save(str(ref_path))

        preview = ref_text.replace("\n", " ").strip()
        if len(preview) > 80:
            preview = preview[:80] + "..."
        references_meta.append(
            {
                "id": ref.ref_id,
                "display_name": ref.display_name,
                "model_file": model_file,
                "ref_file": ref_file,
                "ref_audio": _to_repo_rel(ref.ref_audio),
                "ref_text": _to_repo_rel(ref.ref_text),
                "preview_text": preview,
            }
        )

    default_ref = voice.default_reference
    if default_ref not in {r["id"] for r in references_meta}:
        default_ref = references_meta[0]["id"]

    meta = {
        "id": voice.voice_id,
        "display_name": voice.display_name,
        "sample_rate": sr,
        "model_file": model_file,
        "top_k": int(top_k),
        "references": references_meta,
        "default_reference": default_ref,
    }

    (out_dir / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
    return meta


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", default=str(Path(__file__).with_name("voices.json")))
    parser.add_argument("--out", default=str(REPO_ROOT / "gen_apk" / "voicepacks_out"))
    parser.add_argument("--device", default="cpu")
    parser.add_argument("--top-k", type=int, default=5)
    parser.add_argument("--only", nargs="*", default=None, help="Only export these voice ids")
    args = parser.parse_args()

    os.chdir(str(REPO_ROOT))

    cfg_json = _load_json(Path(args.config))
    model_version, language, voices = _build_voice_cfgs(cfg_json)
    if language != "ja":
        raise SystemExit(f"Current exporter only supports language=ja, got {language!r}")

    out_root = Path(args.out)
    out_root.mkdir(parents=True, exist_ok=True)

    metas: list[dict[str, Any]] = []
    for v in voices:
        if args.only and v.voice_id not in set(args.only):
            continue
        meta = export_one_voice(
            v,
            out_dir=out_root / v.voice_id,
            model_version=model_version,
            device=args.device,
            top_k=args.top_k,
        )
        metas.append(meta)

    index = {
        "model_version": model_version,
        "language": language,
        "voices": metas,
    }
    (out_root / "index.json").write_text(json.dumps(index, ensure_ascii=False, indent=2), encoding="utf-8")

    # Export symbol list for on-device phone-id mapping (v2 symbols).
    # The Kotlin app loads this and builds a symbol->id map at runtime.
    try:
        from text import symbols2

        (out_root / "symbols_v2.json").write_text(
            json.dumps(symbols2.symbols, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
    except Exception as e:
        print(f"WARNING: failed to export symbols_v2.json: {e}")

    print(f"Wrote voicepacks to: {out_root}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

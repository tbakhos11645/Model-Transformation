"""OpenRouter extraction client with serializable multi-turn session state."""
import hashlib
import json
import os
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from schema import BASELINE_JSON_SCHEMA, JSON_SCHEMA, parse, require, validate

CONTRACTS_DIR = Path(__file__).resolve().parent
CONTRACT_FILES = {
    "full": CONTRACTS_DIR / "contract.txt",
    "baseline": CONTRACTS_DIR / "contract_baseline.txt",
}
OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"


def load_contract(profile="full"):
    require(profile in CONTRACT_FILES, f"Unknown prompt profile: {profile}")
    return CONTRACT_FILES[profile].read_bytes()


def default_openrouter_transport(payload, api_key):
    req = Request(
        OPENROUTER_URL,
        json.dumps(payload).encode("utf-8"),
        {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
    )
    try:
        with urlopen(req, timeout=90) as response:
            return json.load(response)
    except HTTPError as exc:
        raise ValueError(
            f"OpenRouter returned HTTP {exc.code}; check model, access and JSON output support"
        ) from exc


def build_response_format(response_format, profile):
    if response_format == "json_object":
        return {"type": "json_object"}
    if response_format == "json_schema":
        schema_obj = BASELINE_JSON_SCHEMA if profile == "baseline" else JSON_SCHEMA
        return {
            "type": "json_schema",
            "json_schema": {
                "name": f"process_spec_{profile}",
                "strict": False,
                "schema": schema_obj,
            },
        }
    raise ValueError(f"Unsupported response_format: {response_format}")


class ExtractionSession:
    """Turn-based conversation state usable for single-shot now and interactive clarify later."""

    def __init__(self, model, prompt_bytes, user_text, profile="full", response_format="json_object", transport=None):
        self.model = model
        self.profile = profile
        self.response_format = response_format
        self.prompt_sha256 = hashlib.sha256(prompt_bytes).hexdigest()
        self.input_sha256 = hashlib.sha256(user_text.encode("utf-8")).hexdigest()
        self.messages = [
            {"role": "system", "content": prompt_bytes.decode("utf-8")},
            {"role": "user", "content": user_text},
        ]
        self.turns = []
        self.transport = transport

    def _call_model(self):
        transport = self.transport
        api_key = os.environ.get("OPENROUTER_API_KEY", "")
        if transport is None:
            require(bool(api_key), "Set OPENROUTER_API_KEY in your local environment")
            transport = lambda payload: default_openrouter_transport(payload, api_key)
        payload = {
            "model": self.model,
            "temperature": 0,
            "response_format": build_response_format(self.response_format, self.profile),
            "messages": self.messages,
        }
        packet = transport(payload)
        raw = packet["choices"][0]["message"]["content"]
        require(isinstance(raw, str), "Provider returned no textual proposal")
        self.messages.append({"role": "assistant", "content": raw})
        self.turns.append({
            "reported_model": packet.get("model"),
            "response_id": packet.get("id"),
        })
        return raw, packet

    def run_single_shot(self, max_retries=0):
        require(type(max_retries) is int and 0 <= max_retries <= 5, "max_retries must be in 0..5")
        raw, packet = self._call_model()
        spec = None
        last_error = None
        for attempt in range(max_retries + 1):
            try:
                spec = parse(raw)
                validate(spec, profile=self.profile)
                last_error = None
                break
            except ValueError as exc:
                last_error = exc
                if attempt == max_retries:
                    break
                self.messages.append({
                    "role": "user",
                    "content": (
                        f"Your previous JSON failed deterministic validation with error: {exc}\n"
                        "Fix only the invalid field(s) or return needs_clarification/unsupported if data is missing. "
                        "Return one JSON object only."
                    ),
                })
                raw, packet = self._call_model()
        return raw, packet, spec, last_error

    def to_dict(self):
        return {
            "profile": self.profile,
            "model": self.model,
            "response_format": self.response_format,
            "prompt_sha256": self.prompt_sha256,
            "input_sha256": self.input_sha256,
            "turns": self.turns,
            "messages": self.messages,
        }


def propose(
    path,
    model,
    out,
    profile="full",
    response_format="json_object",
    max_retries=0,
    transport=None,
):
    prompt_bytes = load_contract(profile)
    text = Path(path).read_text(encoding="utf-8")
    session = ExtractionSession(
        model=model,
        prompt_bytes=prompt_bytes,
        user_text=text,
        profile=profile,
        response_format=response_format,
        transport=transport,
    )
    raw, packet, _spec, err = session.run_single_shot(max_retries=max_retries)
    out = Path(out)
    out.mkdir(parents=True, exist_ok=False)
    (out / "proposed.json").write_text(raw + "\n", encoding="utf-8")
    (out / "metadata.json").write_text(
        json.dumps({
            "provider": "OpenRouter",
            "profile": profile,
            "response_format": response_format,
            "requested_model": model,
            "reported_model": packet.get("model"),
            "response_id": packet.get("id"),
            "temperature": 0,
            "attempts": len(session.turns),
            "prompt_sha256": session.prompt_sha256,
            "input_sha256": session.input_sha256,
        }, indent=2) + "\n",
        encoding="utf-8",
    )
    (out / "session.json").write_text(json.dumps(session.to_dict(), indent=2) + "\n", encoding="utf-8")
    if err is not None:
        raise err

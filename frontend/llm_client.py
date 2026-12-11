"""OpenRouter extraction client with serializable multi-turn session state."""
import hashlib
import json
import os
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

from schema import BASELINE_JSON_SCHEMA, JSON_SCHEMA, parse, require, validate

CONTRACTS_DIR = Path(__file__).resolve().parent
DEFAULT_ENV_PATHS = (CONTRACTS_DIR.parent / ".env", CONTRACTS_DIR / ".env")
CONTRACT_FILES = {
    "full": CONTRACTS_DIR / "prompts" / "contract.txt",
    "baseline": CONTRACTS_DIR / "prompts" / "contract_baseline.txt",
}
OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"
OPENROUTER_AUTH_URL = "https://openrouter.ai/api/v1/auth/key"
OPENROUTER_HEADERS = {
    "HTTP-Referer": "https://github.com/Model-Transformation",
    "X-Title": "BPMN-JaamSim Text-to-Model",
}


def load_contract(profile="full"):
    require(profile in CONTRACT_FILES, f"Unknown prompt profile: {profile}")
    return CONTRACT_FILES[profile].read_bytes()


def parse_dotenv(text):
    """Parse KEY=VALUE lines from a .env file without mutating os.environ."""
    values = {}
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export ") or line.startswith("export\t"):
            line = line[6:].lstrip()
        if "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip()
        if not key:
            continue
        if len(val) >= 2 and val[0] == val[-1] and val[0] in ('"', "'"):
            val = val[1:-1]
        values[key] = val
    return values


def resolve_openrouter_settings(env_file=None, environ=None):
    """Resolve OPENROUTER_API_KEY and OPENROUTER_MODEL with environ > .env precedence."""
    env_map = os.environ if environ is None else environ
    dotenv_values = {}
    dotenv_sources = {}
    if env_file is not None:
        p = Path(env_file)
        require(p.is_file(), f"Env file not found: {p}")
        for k, v in parse_dotenv(p.read_text(encoding="utf-8")).items():
            if v:
                dotenv_values[k] = v
                dotenv_sources[k] = str(p)
    else:
        # Read in reverse priority so repo root .env overrides frontend/.env.
        for candidate in reversed(DEFAULT_ENV_PATHS):
            if candidate.is_file():
                for k, v in parse_dotenv(candidate.read_text(encoding="utf-8")).items():
                    if v:
                        dotenv_values[k] = v
                        dotenv_sources[k] = str(candidate)

    def pick(name):
        env_val = (env_map.get(name) or "").strip()
        if env_val:
            return env_val, "env"
        file_val = (dotenv_values.get(name) or "").strip()
        if file_val:
            return file_val, dotenv_sources[name]
        return "", None

    api_key, api_key_source = pick("OPENROUTER_API_KEY")
    model, model_source = pick("OPENROUTER_MODEL")
    return {
        "api_key": api_key,
        "model": model,
        "api_key_source": api_key_source,
        "model_source": model_source,
    }


def _openrouter_error_detail(exc):
    try:
        raw = exc.read(1000).decode("utf-8", errors="replace").strip()
    except OSError:
        return ""
    if not raw:
        return ""
    try:
        err_obj = json.loads(raw)
        if isinstance(err_obj, dict):
            err = err_obj.get("error")
            if isinstance(err, dict) and err.get("message"):
                return f": {err['message']}"
            if isinstance(err, str) and err:
                return f": {err}"
    except ValueError:
        pass
    return f": {raw[:300]}"


def default_openrouter_transport(payload, api_key):
    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
        **OPENROUTER_HEADERS,
    }
    req = Request(OPENROUTER_URL, json.dumps(payload).encode("utf-8"), headers)
    try:
        with urlopen(req, timeout=90) as response:
            return json.load(response)
    except HTTPError as exc:
        detail = _openrouter_error_detail(exc)
        raise ValueError(
            f"OpenRouter returned HTTP {exc.code}{detail}; check model, access and JSON output support"
        ) from exc
    except URLError as exc:
        raise ValueError(f"Could not reach OpenRouter: {exc.reason}") from exc


def default_auth_transport(url, api_key):
    req = Request(url, headers={"Authorization": f"Bearer {api_key}", **OPENROUTER_HEADERS})
    try:
        with urlopen(req, timeout=30) as response:
            return json.load(response)
    except HTTPError as exc:
        detail = _openrouter_error_detail(exc)
        raise ValueError(f"OpenRouter returned HTTP {exc.code}{detail}; check OPENROUTER_API_KEY") from exc
    except URLError as exc:
        raise ValueError(f"Could not reach OpenRouter: {exc.reason}") from exc


def check_api_key(env_file=None, transport=None, environ=None):
    """Verify OPENROUTER_API_KEY via /api/v1/auth/key without returning the raw key."""
    settings = resolve_openrouter_settings(env_file=env_file, environ=environ)
    api_key = settings["api_key"]
    require(bool(api_key), "Set OPENROUTER_API_KEY in .env (see .env.example) or in your local environment")
    caller = default_auth_transport if transport is None else transport
    packet = caller(OPENROUTER_AUTH_URL, api_key)
    data = packet.get("data") if isinstance(packet, dict) else None
    if not isinstance(data, dict):
        data = packet if isinstance(packet, dict) else {}
    return {
        "valid": True,
        "source": settings["api_key_source"],
        "label": data.get("label"),
        "usage": data.get("usage"),
        "limit": data.get("limit"),
        "is_free_tier": data.get("is_free_tier"),
        "default_model": settings["model"],
    }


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

    def __init__(
        self,
        model,
        prompt_bytes,
        user_text,
        profile="full",
        response_format="json_object",
        transport=None,
        env_file=None,
        environ=None,
    ):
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
        self.env_file = env_file
        self.environ = environ

    def _call_model(self):
        transport = self.transport
        if transport is None:
            api_key = resolve_openrouter_settings(env_file=self.env_file, environ=self.environ)["api_key"]
            require(bool(api_key), "Set OPENROUTER_API_KEY in .env (see .env.example) or in your local environment")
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
    model=None,
    out=None,
    profile="full",
    response_format="json_object",
    max_retries=0,
    transport=None,
    env_file=None,
    environ=None,
):
    resolved_model = model or resolve_openrouter_settings(env_file=env_file, environ=environ)["model"]
    require(bool(resolved_model), "Pass --model or set OPENROUTER_MODEL in .env or your environment")
    require(out is not None, "Output directory is required")
    prompt_bytes = load_contract(profile)
    text = Path(path).read_text(encoding="utf-8")
    session = ExtractionSession(
        model=resolved_model,
        prompt_bytes=prompt_bytes,
        user_text=text,
        profile=profile,
        response_format=response_format,
        transport=transport,
        env_file=env_file,
        environ=environ,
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
            "requested_model": resolved_model,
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

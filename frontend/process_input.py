"""Propose reviewed process data via OpenRouter; validate or compile approved JSON to BPMN XMI and BPSim XML."""
import argparse
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from compiler import BPMN, BPSIM, XMI, XSI, compile_models  # noqa: E402
from llm_client import check_api_key, propose  # noqa: E402
from schema import parse, validate  # noqa: E402


def main():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="cmd", required=True)

    q_check = sub.add_parser("check-key", help="Verify OpenRouter API key configuration against /api/v1/auth/key")
    q_check.add_argument("--env-file", type=Path, default=None)

    q_prop = sub.add_parser("propose", help="Extract structured JSON IR from natural-language text via OpenRouter")
    q_prop.add_argument("text", type=Path)
    q_prop.add_argument("--model", default=None)
    q_prop.add_argument("--out", type=Path, required=True)
    q_prop.add_argument("--profile", choices=("full", "baseline"), default="full")
    q_prop.add_argument("--response-format", choices=("json_object", "json_schema"), default="json_object")
    q_prop.add_argument("--max-retries", type=int, default=0)
    q_prop.add_argument("--env-file", type=Path, default=None)

    q_val = sub.add_parser("validate", help="Validate a JSON IR specification without exporting files")
    q_val.add_argument("reviewed", type=Path)
    q_val.add_argument("--profile", choices=("full", "baseline"), default="full")

    q_exp = sub.add_parser("export", help="Compile a validated JSON IR specification into BPMN XMI and BPSim XML")
    q_exp.add_argument("reviewed", type=Path)
    q_exp.add_argument("--out", type=Path, required=True)
    q_exp.add_argument("--seed", type=int, default=1)
    q_exp.add_argument("--replications", type=int, default=1)
    q_exp.add_argument("--profile", choices=("full", "baseline"), default="full")

    a = p.parse_args()
    if a.cmd == "check-key":
        print(json.dumps(check_api_key(env_file=a.env_file), indent=2))
    elif a.cmd == "propose":
        propose(
            a.text,
            a.model,
            a.out,
            profile=a.profile,
            response_format=a.response_format,
            max_retries=a.max_retries,
            env_file=a.env_file,
        )
    elif a.cmd == "validate":
        validate(parse(a.reviewed.read_text(encoding="utf-8")), profile=a.profile)
    else:
        compile_models(
            parse(a.reviewed.read_text(encoding="utf-8")),
            a.out,
            a.seed,
            a.replications,
            profile=a.profile,
        )


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, KeyError, IndexError, TypeError) as exc:
        sys.exit(str(exc))

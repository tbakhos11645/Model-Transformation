"""Local Xtend + Java build and verification runner (uses Eclipse plugins, zero side-effect in git)."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

REPO_ROOT = Path(__file__).resolve().parent.parent

REQUIRED_BUNDLES = (
    "org.eclipse.xtend.core_",
    "org.eclipse.jdt.core.compiler.batch_",
    "org.eclipse.m2m.atl.emftvm_",
    "org.eclipse.emf.ecore_",
)

DEFAULT_BUNDLE_PREFIXES = (
    "com.google.gson_",
    "com.google.guava_",
    "com.google.guava.failureaccess_",
    "com.google.inject_",
    "jakarta.inject.jakarta.inject-api_",
    "org.antlr.runtime_",
    "org.aopalliance_",
    "org.apache.log4j_",
    "org.eclipse.core.",
    "org.eclipse.emf.",
    "org.eclipse.equinox.",
    "org.eclipse.jdt.core",
    "org.eclipse.m2m.atl.",
    "org.eclipse.osgi_",
    "org.eclipse.text_",
    "org.eclipse.xsd",
    "org.eclipse.xtend.",
    "org.eclipse.xtext.",
    "org.objectweb.asm",
    "org.osgi.",
    "slf4j.",
)


def discover_plugins_dir(repo_root=REPO_ROOT, explicit=None):
    """Locate Eclipse plugins directory from CLI flag, env var, locked toolchain, or ~/.p2/pool/plugins."""
    candidates = []
    if explicit:
        candidates.append(Path(explicit))
    if os.environ.get("ECLIPSE_PLUGINS_DIR"):
        candidates.append(Path(os.environ["ECLIPSE_PLUGINS_DIR"]))
    candidates.append(repo_root / ".build" / "toolchain" / "plugins")
    candidates.append(Path.home() / ".p2" / "pool" / "plugins")
    for cand in candidates:
        if cand.is_dir() and any(cand.glob("*.jar")):
            return cand.resolve()
    raise FileNotFoundError(
        "Could not locate Eclipse plugins directory. Checked: "
        + ", ".join(str(c) for c in candidates)
    )


def discover_java(repo_root=REPO_ROOT, plugins_dir=None):
    """Use locked toolchain java.exe if plugins come from .build/toolchain, otherwise PATH java."""
    if plugins_dir is not None and (repo_root / ".build" / "toolchain" / "plugins").resolve() == plugins_dir.resolve():
        bundled = repo_root / ".build" / "toolchain" / "java" / "bin" / ("java.exe" if os.name == "nt" else "java")
        if bundled.is_file():
            return str(bundled)
    return "java"


def build_classpath(repo_root, plugins_dir):
    """Build deterministic OS classpath from lockfile bundle prefixes (falling back to standard EMF/ATL/Xtend set)."""
    lock_path = repo_root / "build" / "toolchain.lock.json"
    all_jars = sorted(
        (p for p in plugins_dir.glob("*.jar") if ".source_" not in p.name),
        key=lambda p: p.name,
    )
    specs = []
    if lock_path.is_file():
        lock = json.loads(lock_path.read_text(encoding="utf-8"))
        seen = set()
        for entry in lock.get("classpath", []):
            jar_name = Path(entry).name
            bundle, _, ver = jar_name.partition("_")
            prefix = bundle + "_"
            major = ver.split(".", 1)[0] + "." if ver else ""
            if (prefix, major) not in seen:
                seen.add((prefix, major))
                specs.append((prefix, major))
    if not specs:
        specs = [(p, "") for p in DEFAULT_BUNDLE_PREFIXES]

    selected = []
    selected_paths = set()
    for prefix, major in specs:
        matches = [p for p in all_jars if major and p.name.startswith(prefix + major)]
        if not matches:
            matches = [p for p in all_jars if p.name.startswith(prefix)]
        if matches:
            chosen = matches[-1]
            if chosen not in selected_paths:
                selected.append(chosen)
                selected_paths.add(chosen)

    for req in REQUIRED_BUNDLES:
        if not any(p.name.startswith(req) for p in selected):
            raise FileNotFoundError(f"Required bundle '{req}*.jar' not found in {plugins_dir}")

    return [p.as_posix() for p in selected]


def _write_args_file(path, args):
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = ['"' + str(a).replace("\\", "/").replace('"', '\\"') + '"' for a in args]
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def run_java(java_exe, argfile_path, args, cwd=None):
    """Run Java with an @argfile to avoid Windows command-line length limits."""
    _write_args_file(argfile_path, args)
    subprocess.run([java_exe, f"@{argfile_path}"], cwd=cwd, check=True)


def _clean_build_outputs(build_dir):
    for sub in ("com", "xtend-gen", "jaamsim", "model-classes"):
        target = build_dir / sub
        if target.exists():
            shutil.rmtree(target)
    for cls in build_dir.glob("*.class"):
        cls.unlink()


def compile_project(repo_root=REPO_ROOT, plugins_dir=None, build_dir=None, clean=True):
    """Compile Xtend templates, main Java sources, and integration tests into .build/."""
    repo_root = Path(repo_root).resolve()
    plugins_dir = discover_plugins_dir(repo_root, plugins_dir)
    java_exe = discover_java(repo_root, plugins_dir)
    build_dir = Path(build_dir) if build_dir else repo_root / ".build"
    build_dir.mkdir(parents=True, exist_ok=True)
    if clean:
        _clean_build_outputs(build_dir)

    cp_entries = build_classpath(repo_root, plugins_dir)
    plugins_cp = os.pathsep.join(cp_entries)

    xtend_gen_dir = build_dir / "xtend-gen"
    xtend_src_dir = repo_root / "com.your.m2t" / "src"
    xtend_args = [
        "-cp", plugins_cp,
        "org.eclipse.xtend.core.compiler.batch.Main",
        "-d", xtend_gen_dir.as_posix(),
        "-cp", plugins_cp,
        xtend_src_dir.as_posix(),
    ]
    xtend_args_file = build_dir / "xtend.args"
    _write_args_file(xtend_args_file, xtend_args)
    subprocess.run([java_exe, f"@{xtend_args_file}"], check=True)

    sources = []
    sources.extend(sorted(p.as_posix() for p in xtend_gen_dir.rglob("*.java")))
    sources.extend(sorted(p.as_posix() for p in (repo_root / "com.yourorg.main" / "src").rglob("*.java")))
    tests_java_dir = repo_root / "tests" / "java"
    if tests_java_dir.is_dir():
        sources.extend(sorted(p.as_posix() for p in tests_java_dir.rglob("*.java")))
    for extra in ("TransformationSmokeTest.java", "GenerateBpsim.java"):
        cand = repo_root / "tests" / extra
        if cand.is_file():
            sources.append(cand.as_posix())

    main_args = [
        "-cp", plugins_cp,
        "org.eclipse.jdt.internal.compiler.batch.Main",
        "-17", "-encoding", "UTF-8",
        "-cp", plugins_cp,
        "-d", build_dir.as_posix(),
        *sources,
    ]
    main_args_file = build_dir / "main.args"
    _write_args_file(main_args_file, main_args)
    subprocess.run([java_exe, f"@{main_args_file}"], check=True)

    test_cp = os.pathsep.join([build_dir.as_posix(), *cp_entries])
    test_args_file = build_dir / "test.args"
    _write_args_file(test_args_file, ["-cp", test_cp, "TransformationSmokeTest", repo_root.as_posix()])
    return {"java_exe": java_exe, "plugins_dir": plugins_dir, "build_dir": build_dir, "test_cp": test_cp}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--plugins-dir", type=Path, default=None, help="Eclipse plugins directory (defaults to ECLIPSE_PLUGINS_DIR, .build/toolchain/plugins, or ~/.p2/pool/plugins)")
    p.add_argument("--compile-only", action="store_true", help="Only compile Xtend and Java without running smoke tests")
    p.add_argument("--no-clean", action="store_true", help="Keep existing .build classfiles/directories")
    p.add_argument("--jaamsim", type=Path, default=None, help="Also run verify-jaamsim.py using this JaamSim executable")
    p.add_argument("--kpi-suite", action="store_true", help="Also run jaamsim_kpi.py --verify-suite (requires --jaamsim)")
    a = p.parse_args()

    info = compile_project(REPO_ROOT, plugins_dir=a.plugins_dir, clean=not a.no_clean)
    if a.compile_only:
        print(f"OK: compiled Xtend and Java into {info['build_dir']}")
        return

    java_exe = info["java_exe"]
    test_cp = info["test_cp"]
    build_dir = info["build_dir"]
    run_java(java_exe, build_dir / "generate-bpsim.args", ["-cp", test_cp, "GenerateBpsim", str(REPO_ROOT)])
    run_java(java_exe, build_dir / "test.args", ["-cp", test_cp, "TransformationSmokeTest", str(REPO_ROOT)])
    for model_xmi, out_prefix, duration, bpsim_xml, scenario in (
        ("tests/fixtures/manufacturing.xmi", ".build/manufacturing", "60", "tests/fixtures/manufacturing.bpsim.xml", "manufacturing"),
        ("com.yourorg.main/sample_in/first-bpsim-test.xmi", ".build/first-bpsim-test", "60", "com.yourorg.main/sample_in/first-bpsim-test.bpsim.xml", "baseline"),
        ("com.yourorg.main/sample_in/second-bpsim-test.xmi", ".build/second-bpsim-test", "60", "com.yourorg.main/sample_in/second-bpsim-test.bpsim.xml", "congested"),
        ("com.yourorg.main/sample_in/second-bpsim-test.xmi", ".build/second-bpsim-warmup", "60", "com.yourorg.main/sample_in/second-bpsim-test.bpsim.xml", "warmed"),
        ("com.yourorg.main/sample_in/third-bpsim-test.xmi", ".build/third-bpsim-test", "60", "com.yourorg.main/sample_in/third-bpsim-test.bpsim.xml", "replicated"),
    ):
        run_java(
            java_exe,
            build_dir / "run-fixture.args",
            ["-cp", test_cp, "com.yourorg.main.Main", model_xmi, out_prefix, str(REPO_ROOT), duration, bpsim_xml, scenario],
            cwd=str(REPO_ROOT),
        )

    if a.jaamsim:
        subprocess.run(
            [sys.executable, str(REPO_ROOT / "scripts" / "verify-jaamsim.py"), "--jaamsim", str(a.jaamsim), "--build-dir", str(build_dir)],
            check=True,
        )
        if a.kpi_suite:
            subprocess.run(
                [sys.executable, str(REPO_ROOT / "scripts" / "jaamsim_kpi.py"), "--jaamsim", str(a.jaamsim), "--verify-suite", "--build-dir", str(build_dir)],
                check=True,
            )


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, FileNotFoundError, OSError) as exc:
        sys.exit(str(exc))

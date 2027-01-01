#!/usr/bin/env python3
"""Generate a compile-only ABI for the stock CloudStream Compose home.

The prerelease classes.jar does not contain the shared Compose classes. Generate
declarations from the official APK's DEX (no code) and use real Compose AAR JVM
classes for inlining. None are shipped in the extensions. Keep in Gradle cache,
not in Git. Runtime ABI compatibility is checked before installing a bridge.
"""
import argparse
import collections
import concurrent.futures
import hashlib
import json
import os
import pathlib
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile

RELEASE = "https://api.github.com/repos/recloudstream/cloudstream/releases/tags/pre-release"
DEX_TOOLS = "https://github.com/pxb1988/dex2jar/releases/download/v2.4/dex-tools-v2.4.zip"
DEX_TOOLS_SHA = "ee7c45eb3c1d2474a6145d8d447e651a736a22d9664b6d3d3be5a5a817dda23a"
KOTLIN = "https://github.com/JetBrains/kotlin/releases/download/v2.4.0/kotlin-compiler-2.4.0.zip"
KOTLIN_SHA = "ba1b9e6eb6ddc3275079224f2e9ea4a2b02eef7d59ce2d38404f04b22613c20a"
GOOGLE = "https://dl.google.com/dl/android/maven2/"
CENTRAL = "https://repo.maven.apache.org/maven2/"
# Android variants of the host's verified Compose dependency versions.
LIBS = [
    ("runtime", GOOGLE, "androidx/compose/runtime/runtime-android", "1.12.0", "aar"),
    ("runtime-saveable", GOOGLE, "androidx/compose/runtime/runtime-saveable-android", "1.12.0", "aar"),
    ("foundation", GOOGLE, "androidx/compose/foundation/foundation-android", "1.12.0", "aar"),
    ("foundation-layout", GOOGLE, "androidx/compose/foundation/foundation-layout-android", "1.12.0", "aar"),
    ("ui", GOOGLE, "androidx/compose/ui/ui-android", "1.12.0", "aar"),
    ("ui-graphics", GOOGLE, "androidx/compose/ui/ui-graphics-android", "1.12.0", "aar"),
    ("ui-unit", GOOGLE, "androidx/compose/ui/ui-unit-android", "1.12.0", "aar"),
    ("ui-text", GOOGLE, "androidx/compose/ui/ui-text-android", "1.12.0", "aar"),
    ("ui-geometry", GOOGLE, "androidx/compose/ui/ui-geometry-android", "1.12.0", "aar"),
    ("animation", GOOGLE, "androidx/compose/animation/animation-android", "1.12.0", "aar"),
    ("animation-core", GOOGLE, "androidx/compose/animation/animation-core-android", "1.12.0", "aar"),
    ("material3", GOOGLE, "androidx/compose/material3/material3-android", "1.5.0-alpha22", "aar"),
    ("material-ripple", GOOGLE, "androidx/compose/material/material-ripple-android", "1.12.0", "aar"),
    ("activity-compose", GOOGLE, "androidx/activity/activity-compose", "1.13.0", "aar"),
    ("lifecycle-viewmodel-compose", GOOGLE, "androidx/lifecycle/lifecycle-viewmodel-compose-android", "2.11.0", "aar"),
    ("lifecycle-viewmodel", GOOGLE, "androidx/lifecycle/lifecycle-viewmodel-android", "2.11.0", "aar"),
    ("coil-compose", CENTRAL, "io/coil-kt/coil3/coil-compose-android", "3.3.0", "aar"),
    ("coil-compose-core", CENTRAL, "io/coil-kt/coil3/coil-compose-core-android", "3.3.0", "aar"),
    ("coil-core", CENTRAL, "io/coil-kt/coil3/coil-core-android", "3.3.0", "aar"),
    ("compose-resources", CENTRAL, "org/jetbrains/compose/components/components-resources-android", "1.12.0", "aar"),
    ("immutable", CENTRAL, "org/jetbrains/kotlinx/kotlinx-collections-immutable-jvm", "0.5.2", "jar"),
    ("coroutines", CENTRAL, "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm", "1.11.0", "jar"),
]
# Only ABI classes relevant to Kotlin/Compose, not all apps and native binaries.
PREFIXES = ("com/lagradost/cloudstream", "com/mihon/", "androidx/",
            "org/jetbrains/compose/", "coil3/", "kotlinx/collections/immutable/",
            "kotlinx/coroutines/")

def sha(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def fetch(url, path, expected=None):
    path = pathlib.Path(path)
    if path.exists() and (not expected or sha(path) == expected):
        return path
    tmp = path.with_suffix(path.suffix + ".part")
    tmp.unlink(missing_ok=True)
    subprocess.run(["curl", "--fail", "--location", "--silent", "--show-error",
                    "--retry", "2", "--connect-timeout", "20", "--max-time", "180",
                    "--output", str(tmp), url], check=True)
    if expected and sha(tmp) != expected:
        tmp.unlink(missing_ok=True)
        raise RuntimeError("SHA256 mismatch: " + path.name)
    tmp.replace(path)
    return path

def release_metadata():
    # Actions runners share unauthenticated API rate limits. Use the job's
    # short-lived GitHub token for this public metadata request only.
    token = os.getenv("HSP_COMPOSE_API_TOKEN")
    command = ["curl", "-fsSL", "--retry", "2", "--max-time", "45"]
    if token:
        # Keep the token out of argv and CalledProcessError diagnostics.
        command += ["--config", "-"]
        config = 'header = "Authorization: Bearer ' + token + '"\n'
    else:
        config = None
    result = subprocess.run(command + [RELEASE], input=config, text=True,
                            stdout=subprocess.PIPE, check=True)
    return json.loads(result.stdout)

def varint(n):
    out = bytearray()
    while n >= 128:
        out.append((n & 127) | 128); n >>= 7
    out.append(n)
    return bytes(out)

def field(num, data):
    return varint(num * 8 + 2) + varint(len(data)) + data

def module_mapping(parts):
    # Kotlin module package-parts table: metadata version 2.4.0; only actual
    # extracted facade classes, no synthetic executable/method declarations.
    data = struct.pack(">5i", 3, 2, 4, 0, 0)
    for pkg, names in sorted(parts.items()):
        value = field(1, pkg.encode()) + b"".join(field(2, x.encode()) for x in sorted(names))
        data += field(1, value)
    return data + field(4, b"") + field(5, b"")

def assemble(out, real_jars, dex_jars, host_classes=None):
    seen, parts = set(), collections.defaultdict(set)
    def add(jar, derive):
        with zipfile.ZipFile(jar) as z:
            for name in z.namelist():
                if name in seen:
                    continue
                if name.endswith(".class") and name.startswith(PREFIXES):
                    output.writestr(name, z.read(name)); seen.add(name)
                    if derive and name.endswith("Kt.class") and "$" not in name:
                        pkg, cls = name.rsplit("/", 1)
                        parts[pkg.replace("/", ".")].add(cls[:-6])
                elif not derive and name.startswith("META-INF/") and name.endswith(".kotlin_module"):
                    output.writestr(name, z.read(name)); seen.add(name)
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=4) as output:
        for jar in real_jars: add(jar, False)
        # Include the officially compiled app/library methods before DEX
        # declarations, keeping real inline bodies wherever they exist.
        if host_classes: add(host_classes, False)
        for jar in dex_jars: add(jar, True)
        output.writestr("META-INF/cloudstream_shared_dex.kotlin_module", module_mapping(parts))
    for item in ("com/lagradost/cloudstream4/compose/SearchViewsKt.class",
                 "com/lagradost/cloudstream4/viewmodels/HomeViewModel.class",
                 "com/lagradost/cloudstream3/ui/home/HomeScreen.class",
                 "androidx/compose/runtime/Composer.class"):
        if item not in seen:
            raise RuntimeError("Missing host Compose ABI: "+item)

def plugin_api(full, out):
    # The complete DEX ABI is needed by the isolated bridge compiler. Do not
    # put no-code AndroidX/Media3/legacy host declarations ahead of the regular
    # plugin's existing dependencies. Expose only the newly required packages.
    prefixes = ("com/lagradost/cloudstream4/", "com/lagradost/cloudstream3/ui/home/HomeScreen",
                "com/mihon/", "androidx/compose/",
                "androidx/activity/compose/", "androidx/lifecycle/viewmodel/compose/",
                "org/jetbrains/compose/", "coil3/compose/")
    out.parent.mkdir(parents=True, exist_ok=True)
    parts = collections.defaultdict(set)
    with zipfile.ZipFile(full) as source, zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED) as target:
        for name in source.namelist():
            if name.endswith(".class") and name.startswith(prefixes):
                target.writestr(name, source.read(name))
                if name.startswith(("com/lagradost/cloudstream4/", "com/mihon/")) and name.endswith("Kt.class") and "$" not in name:
                    pkg, cls = name.rsplit("/", 1)
                    parts[pkg.replace("/", ".")].add(cls[:-6])
            elif name.startswith("META-INF/") and name.endswith(".kotlin_module") and name != "META-INF/cloudstream_shared_dex.kotlin_module":
                target.writestr(name, source.read(name))
        target.writestr("META-INF/cloudstream_shared_dex.kotlin_module", module_mapping(parts))

def compile_bridge(args):
    if not args.bridge_source or not args.bridge_classes or not args.bridge_jar or not args.android_jar:
        raise ValueError("All bridge compiler paths are required")
    if not args.out.is_file() or not args.android_jar.is_file():
        raise FileNotFoundError("Compose host ABI or Android SDK jar missing")
    cache = pathlib.Path(os.getenv("GRADLE_USER_HOME", pathlib.Path.home()/".gradle"))/"caches"/"hsp-compose-home"
    cache.mkdir(parents=True, exist_ok=True)
    override = os.getenv("CLOUDSTREAM_COMPOSE_KOTLINC")
    compiler = pathlib.Path(override).resolve() if override else cache/"kotlin-2.4.0"/"kotlinc"/"bin"/"kotlinc"
    if not compiler.is_file():
        if override:
            raise FileNotFoundError("CLOUDSTREAM_COMPOSE_KOTLINC not found")
        archive = fetch(KOTLIN, cache/"kotlin-compiler-2.4.0.zip", KOTLIN_SHA)
        with tempfile.TemporaryDirectory(prefix="kotlin-compiler-", dir=cache) as td:
            with zipfile.ZipFile(archive) as z: z.extractall(td)
            target = cache/"kotlin-2.4.0"
            if not target.exists():
                target.mkdir()
                pathlib.Path(td, "kotlinc").rename(target/"kotlinc")
            elif not compiler.is_file():
                raise RuntimeError("Kotlin compiler cache is incomplete")
    compiler_plugin = compiler.parent.parent/"lib"/"compose-compiler-plugin.jar"
    if not compiler_plugin.is_file():
        raise FileNotFoundError("Compose compiler plugin missing")
    sources = sorted(args.bridge_source.rglob("*.kt"))
    if not sources:
        raise FileNotFoundError("Shared Compose bridge source missing")
    if args.hero_source:
        if not args.hero_classes or not args.hero_jar:
            raise ValueError("Elevate hero output paths missing")
        sources += sorted(args.hero_source.rglob("*.kt"))
    with tempfile.TemporaryDirectory(prefix="compose-bridge-") as td:
        stage = pathlib.Path(td)/"classes"
        stage.mkdir()
        cp = os.pathsep.join((str(args.android_jar.resolve()), str(args.out.resolve())))
        subprocess.run(["bash", str(compiler), "-cp", cp, "-Xplugin="+str(compiler_plugin),
                        "-jvm-target", "11", "-module-name", "hsp_compose_home_bridge",
                        *map(str, sources), "-d", str(stage)], check=True)
        if args.hero_source:
            # Both renderers need Kotlin 2.4's Compose lowering, but only
            # Elevate receives the hero class definitions.
            subdir = pathlib.Path("com/hsp1020/homecompose/hero")
            hero_stage = stage / subdir
            if not hero_stage.is_dir():
                raise RuntimeError("Elevate hero classes missing")
            shutil.rmtree(args.hero_classes, ignore_errors=True)
            (args.hero_classes / subdir).parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(hero_stage), str(args.hero_classes / subdir))
            args.hero_jar.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(args.hero_jar, "w", compression=zipfile.ZIP_DEFLATED) as out:
                for file in sorted(args.hero_classes.rglob("*.class")):
                    out.write(file, file.relative_to(args.hero_classes))
        # KotlinCompile consumes the JAR as compileOnly; compileDex explicitly
        # receives the same class directory as program input for each plugin.
        # Host and Compose libraries are never program inputs.
        shutil.rmtree(args.bridge_classes, ignore_errors=True)
        shutil.copytree(stage, args.bridge_classes)
        args.bridge_jar.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(args.bridge_jar, "w", compression=zipfile.ZIP_DEFLATED) as out:
            for file in sorted(stage.rglob("*")):
                if file.is_file():
                    out.write(file, file.relative_to(stage))
    if args.plugin_api:
        plugin_api(args.out, args.plugin_api)
    print("Compiled shared bridge", args.bridge_jar, sha(args.bridge_jar))

def main():
    p = argparse.ArgumentParser()
    p.add_argument("--out", required=True, type=pathlib.Path)
    p.add_argument("--local-inputs", type=pathlib.Path, help="Use already downloaded APK/DEX/AAR proof directory.")
    p.add_argument("--compile-bridge", action="store_true")
    p.add_argument("--bridge-source", type=pathlib.Path)
    p.add_argument("--bridge-classes", type=pathlib.Path)
    p.add_argument("--bridge-jar", type=pathlib.Path)
    p.add_argument("--plugin-api", type=pathlib.Path)
    p.add_argument("--hero-source", type=pathlib.Path)
    p.add_argument("--hero-classes", type=pathlib.Path)
    p.add_argument("--hero-jar", type=pathlib.Path)
    p.add_argument("--android-jar", type=pathlib.Path)
    args = p.parse_args()
    if args.compile_bridge:
        compile_bridge(args)
        return
    out = args.out.resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    if args.local_inputs:
        folder = args.local_inputs
        real = [folder/"runtime-real.jar", *sorted((folder/"real-aar").glob("*.jar"))]
        dex = sorted(folder.glob("*-api.jar"))
        assemble(out, real, dex, folder/"cs-classes.jar")
        print("Generated compile-only Compose ABI:", out, sha(out))
        return
    cache = pathlib.Path(os.getenv("GRADLE_USER_HOME", pathlib.Path.home()/".gradle"))/"caches"/"hsp-compose-home"
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="compose-api-") as tmpname:
        tmp = pathlib.Path(tmpname)
        # The official prerelease tag is rolling. Cache by the asset digest
        # (or asset identifier). Refuse network or ABI failures, never ship
        # internally generated placeholder runtime classes.
        release = release_metadata()
        assets = {a["name"]: a for a in release.get("assets", [])}
        asset = assets["app-prerelease-release.apk"]
        classes = assets["classes.jar"]
        expected = (asset.get("digest") or "").removeprefix("sha256:") or None
        classes_digest = (classes.get("digest") or "").removeprefix("sha256:") or None
        key = (expected or str(asset["id"])) + "-" + (classes_digest or str(classes["id"])) + "-" + sha(pathlib.Path(__file__))[:16]
        cached = cache/(hashlib.sha256(key.encode()).hexdigest() + ".jar")
        if cached.is_file():
            shutil.copyfile(cached, out); print("Compose ABI cache hit"); return
        apk = fetch(asset["browser_download_url"], tmp/"host.apk", expected)
        host = fetch(classes["browser_download_url"], tmp/"classes.jar", classes_digest)
        dex_zip = fetch(DEX_TOOLS, cache/"dex2jar-v2.4.zip", DEX_TOOLS_SHA)
        toolsdir = tmp/"tools"
        with zipfile.ZipFile(dex_zip) as z:
            z.extractall(toolsdir)
        d2j = next(toolsdir.rglob("d2j-dex2jar.sh"))
        with zipfile.ZipFile(apk) as z:
            dexs = []
            for name in z.namelist():
                if re.fullmatch(r"classes\d*\.dex", name):
                    path = tmp/name; path.write_bytes(z.read(name)); dexs.append(path)
        def to_jar(dex):
            dest = dex.with_suffix(".jar")
            subprocess.run(["bash", str(d2j), "-nc", "-f", "-o", str(dest), str(dex)], check=True)
            return dest
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            dex_jars = list(pool.map(to_jar, sorted(dexs)))
        def lib(spec):
            name, base, coordinate, version, ext = spec
            slug = coordinate.rsplit("/", 1)[-1]
            url = f"{base}{coordinate}/{version}/{slug}-{version}.{ext}"
            src = fetch(url, cache/f"{slug}-{version}.{ext}")
            if ext == "jar": return src
            dest = tmp/(name+".jar")
            with zipfile.ZipFile(src) as z: dest.write_bytes(z.read("classes.jar"))
            return dest
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            real = list(pool.map(lib, LIBS))
        stage = tmp/"api.jar"
        assemble(stage, real, dex_jars, host)
        shutil.copyfile(stage, cached)
        shutil.copyfile(stage, out)
        print("Generated compile-only Compose ABI:", sha(out))

if __name__ == "__main__":
    main()

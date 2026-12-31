"""What the build files, resources and docs have to agree on. Each check is a bug this project once had."""
import pathlib
import re
import struct
import subprocess
import sys

root = pathlib.Path(__file__).resolve().parent.parent
read = lambda path: (root / path).read_text(encoding="utf-8")
failed = False


def check(what, problems):
    global failed
    problems = list(problems) if not isinstance(problems, bool) else ([] if problems else ["no"])
    print("FAILED" if problems else "ok    ", what, *problems[:5])
    failed |= bool(problems)


library, app = read("liquidglass/build.gradle.kts"), read("app/build.gradle.kts")
workflow, docs = read(".github/workflows/release.yml"), read("README.md") + read("llms.txt")

mode = subprocess.run(["git", "ls-files", "-s", "gradlew"], cwd=root, capture_output=True, text=True).stdout
check("gradlew can be executed (4f917af)", mode.startswith("100755"))
check("native code is optimised in every build type (07f4922)",
      bool(re.search(r"target_compile_options\([^)]*PRIVATE\s+-O[23]\b", read("liquidglass/src/main/cpp/CMakeLists.txt"))))
check("the release workflow installs no package that is gone (42e6bd7)", bool(re.search(r"^\s+packages: platform-tools$", workflow, re.M)))
check("the release workflow uses the library's NDK and CMake",
      f'ndk;{re.search(r"ndkVersion = .([0-9.]+)", library)[1]}"' in workflow
      and f'cmake;{re.search(r"version = .(3[0-9.]+)", library)[1]}"' in workflow)

version = re.search(r'artifactId = "liquidglass"\s+version = "([0-9.]+)"', library)[1]
check("library, app and docs name one version",
      [v for v in re.findall(r'versionName = "([^"]+)"', app) + re.findall(r"com\.github\.[\w-]+:[\w-]+:v([0-9.]+[0-9])", docs) if v != version])
address = re.search(r'groupId = "([^"]+)"', library)[1] + ":Liquid-Glass-Android"
named = [re.findall(r'implementation\("(com\.github\.[^:"]+:[^:"]+):', text) for text in (library, workflow, docs)]
check("docs, build file and releases name this repository to depend on (2d6f78c)",
      ["none given"] * (not all(named)) + sorted({a for found in named for a in found} - {address}))
check("pictures in the docs exist, with / (2caa072)",
      [p for p in re.findall(r'(?:src="|\]\()(assets[^")]+)', docs) if "\\" in p or not (root / p).exists()])

for module in "app", "liquidglass":
    def strings(folder):
        found = re.findall(r'<string name="([^"]+)"[^>]*>(.*?)</string>', read(f"{module}/src/main/res/{folder}/strings.xml"), re.S)
        return {k: sorted(re.findall(r"%(?:\d+\$)?[-+0-9.]*[a-z]", v)) for k, v in found}
    en, zh = strings("values"), strings("values-zh")
    untranslatable = set(re.findall(r'name="([^"]+)"[^>]*translatable="false"', read(f"{module}/src/main/res/values/strings.xml")))
    check(f"{module}: every text in both languages, with the same arguments (a380d7a)",
          [k for k in sorted((en.keys() | zh.keys()) - untranslatable) if en.get(k) != zh.get(k)])

literal = re.compile(r'"(?:[^"\\\n]|\\.)*"')
hard = []
for f in (root / "app/src/main/java").rglob("*.kt"):
    for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
        code = line.split("//")[0]
        if "Log." not in code and not code.strip().startswith(("*", "/*")) and any(re.search("[\u4e00-\u9fff]", s) for s in literal.findall(code)):
            hard.append(f"{f.name}:{n}")
check("no text in only one language in the app's code (a380d7a)", hard)


def alignment(elf):
    """The smallest alignment of a 64-bit library's loaded segments."""
    offset, size, count = struct.unpack_from("<Q", elf, 32)[0], *struct.unpack_from("<HH", elf, 54)
    headers = [struct.unpack_from("<IIQQQQQQ", elf, offset + i * size) for i in range(count)]
    return min(h[7] for h in headers if h[0] == 1)


check("64-bit libraries are made for 16 KB pages (ed8e871)", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" in library)
built = sorted(root.glob("liquidglass/build/intermediates/stripped_native_libs/*/*/out/lib/arm64-v8a/*.so"))
if built:
    check("... and the built ones are", [str(p.relative_to(root)) for p in built if alignment(p.read_bytes()) < 0x4000])

sys.exit(failed)

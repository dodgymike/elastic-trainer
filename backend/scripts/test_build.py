#!/usr/bin/env python3
"""Tests for build.sh, run on a tiny module in throwaway git repos. Needs bash, git, go and zip.
   python3 backend/scripts/test_build.py"""
import hashlib
import os
import pathlib
import shutil
import struct
import subprocess
import tempfile
import unittest
import zipfile

SCRIPT = pathlib.Path(__file__).with_name("build.sh")
# Source types go build reads. build.sh refuses an ignored file of any type under cmd, internal or vendor.
INPUTS = ("go", "s", "S", "sx", "syso", "c", "cc", "cpp", "cxx", "h", "hh", "hpp", "hxx", "m", "f", "F", "for", "f90",
          "swig", "swigcxx")
MAIN = 'package main\n\nimport "fmt"\n\nfunc main() { fmt.Println(greeting) }\n'


def files(sweep=True, greeting="one"):
    out = {".gitignore": "dist/\n", "backend/go.mod": "module example.com/fixture/backend\n\ngo 1.27\n"}
    for cmd in ("api", "sweep") if sweep else ("api",):
        out[f"backend/cmd/{cmd}/main.go"] = MAIN
        out[f"backend/cmd/{cmd}/greeting.go"] = f'package main\n\nvar greeting = "{cmd} {greeting}"\n'
    return out


@unittest.skipUnless(shutil.which("go") and shutil.which("zip"), "needs go and zip on PATH")
class Case(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.top = pathlib.Path(tmp.name).resolve()
        (cls.top / "home").mkdir()
        # The caller's caches stay warm; everything else comes from the throwaway HOME.
        real = subprocess.run(["go", "env", "GOCACHE", "GOROOT"], check=True, capture_output=True, text=True)
        cls.gocache, cls.goroot = real.stdout.split()
        cls.env = {
            "PATH": os.environ["PATH"], "HOME": str(cls.top / "home"), "GOCACHE": cls.gocache,
            "GOPATH": str(cls.top / "gopath"), "GOMODCACHE": str(cls.top / "modcache"), "GOTOOLCHAIN": "local",
            "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1", "GIT_CEILING_DIRECTORIES": str(cls.top),
        }

    def setUp(self):
        self.dir = pathlib.Path(tempfile.mkdtemp(dir=self.top))
        self.addCleanup(shutil.rmtree, self.dir, True)

    def git(self, repo, *args):
        done = subprocess.run(["git", "-C", str(repo), "-c", "user.name=t", "-c", "user.email=t@example.com", *args],
                              env=self.env, check=True, capture_output=True, text=True)
        return done.stdout.strip()

    def write(self, repo, contents):
        for name, text in contents.items():
            path = repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)

    def commit(self, repo, contents):
        self.write(repo, contents)
        self.git(repo, "add", "--all")
        self.git(repo, "commit", "-q", "-m", "fixture")
        return self.git(repo, "rev-parse", "HEAD")

    def repo(self, name="repo", contents=None):
        repo = self.dir / name
        (repo / "backend/scripts").mkdir(parents=True)
        shutil.copy(SCRIPT, repo / "backend/scripts/build.sh")
        self.git(repo, "init", "-q", "-b", "main")
        self.commit(repo, files() if contents is None else contents)
        return repo

    def clone(self, source, name):
        target = self.dir / name
        target.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git", "clone", "-q", "--no-hardlinks", str(source), str(target)], env=self.env, check=True,
                       capture_output=True)
        return target

    def build(self, repo, *args, umask=0o022, **env):
        done = subprocess.run(["bash", str(repo / "backend/scripts/build.sh"), *args], cwd=self.dir,
                              env=self.env | env, capture_output=True, text=True, umask=umask, timeout=240)
        self.assertEqual(list(repo.glob("backend/dist/.build.*")), [], "a temp dir was left behind")
        return done

    def built(self, repo, *args, **kwargs):
        done = self.build(repo, *args, **kwargs)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        return done

    def zips(self, repo):
        """Name to SHA-256: a failed comparison of whole zips would take unittest minutes to print."""
        return {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (repo / "backend/dist").glob("*.zip")}

    def shim(self, tool, body):
        """A PATH where `tool` runs the bash line(s) `body`, then the real tool."""
        shim = pathlib.Path(tempfile.mkdtemp(dir=self.dir))
        real = shutil.which(tool)
        (shim / tool).write_text(f'#!/usr/bin/env bash\nreal="{real}"\n{body}\nexec "$real" "$@"\n')
        (shim / tool).chmod(0o755)
        return f"{shim}{os.pathsep}{self.env['PATH']}"

    def refused(self, repo, message, *args, **env):
        # Zips left by an earlier build must not survive a refusal.
        self.write(repo, {"backend/dist/api.zip": "stale", "backend/dist/sweep.zip": "stale"})
        done = self.build(repo, *args, **env)
        self.assertEqual(done.returncode, 1, done.stdout + done.stderr)
        self.assertIn(message, done.stderr)
        self.assertEqual(self.zips(repo), {})
        return done

    def test_reproducible_across_clones_and_hostile_environment(self):
        origin = self.repo()
        first = self.clone(origin, "first")
        second = self.clone(origin, "much/deeper/second-clone")
        self.built(first, umask=0o000, TZ="Pacific/Kiritimati")
        self.built(second, umask=0o077, TZ="America/Adak", ZIPOPT="-0", ZIP="-0",
                   GOFLAGS="-gcflags=all=-N -ldflags=-s", GOEXPERIMENT="nosuchexperiment", GOOS="windows",
                   GOARCH="amd64", GOARM64="v8.5", CGO_ENABLED="1", GOFIPS140="latest", GOWORK="/nonexistent/go.work",
                   GIT_DIR="/nonexistent", GIT_WORK_TREE="/nonexistent", GIT_INDEX_FILE="/nonexistent",
                   GIT_COMMON_DIR="/nonexistent", GIT_OBJECT_DIRECTORY="/nonexistent", GOROOT="/nonexistent/goroot",
                   GO111MODULE="off", GOCACHEPROG="/nonexistent/cacheprog")
        self.assertEqual(sorted(self.zips(first)), ["api.zip", "sweep.zip"])
        self.assertEqual(self.zips(first), self.zips(second))

        for name in self.zips(first):
            with self.subTest(name), zipfile.ZipFile(first / "backend/dist" / name) as archive:
                (entry,) = archive.infolist()
                self.assertEqual(entry.filename, "bootstrap")
                self.assertEqual(entry.external_attr >> 16, 0o100755)
                self.assertEqual(entry.date_time, (2000, 1, 1, 0, 0, 0))
                self.assertEqual(entry.extra, b"")
                head = archive.read(entry)[:20]
                self.assertEqual(head[:6], b"\x7fELF\x02\x01")
                self.assertEqual(struct.unpack("<H", head[18:20]), (183,), "not arm64")

    def test_a_local_tag_does_not_change_the_output(self):
        origin = self.repo()
        plain = self.clone(origin, "plain")
        tagged = self.clone(origin, "tagged")
        self.git(tagged, "tag", "backend/v1.2.3")
        self.built(plain)
        self.built(tagged)
        self.assertEqual(self.zips(plain), self.zips(tagged))

    def test_another_commit_gives_another_zip_and_reports_it(self):
        repo = self.repo()
        seen = []
        # The second commit changes no Go source: the commit itself is part of the binary.
        for extra in ({}, {"README": "two\n"}):
            if extra:
                self.commit(repo, extra)
            head = self.git(repo, "rev-parse", "HEAD")
            done = self.built(repo)
            lines = done.stdout.splitlines()
            self.assertIn(f"commit: {head}", lines)
            for name, digest in self.zips(repo).items():
                self.assertIn(f"{digest}  dist/{name}", lines)
            self.assertNotIn("DIRTY", done.stdout)
            seen.append(self.zips(repo))
        for name in ("api.zip", "sweep.zip"):
            self.assertNotEqual(seen[0][name], seen[1][name])

    def test_missing_sweep_is_said_and_the_stale_zip_removed(self):
        repo = self.repo(contents=files(sweep=False))
        self.write(repo, {"backend/dist/sweep.zip": "stale"})
        done = self.built(repo)
        self.assertIn("sweep: skipped", done.stdout)
        self.assertEqual(list(self.zips(repo)), ["api.zip"])

    def test_dirty_trees(self):
        def modified(repo):
            self.write(repo, {"backend/cmd/api/greeting.go": 'package main\n\nvar greeting = "edited"\n'})

        def staged(repo):
            modified(repo)
            self.git(repo, "add", "--all")

        def untracked(repo):
            self.write(repo, {"untracked.txt": "x\n"})

        def hidden_untracked(repo):
            self.git(repo, "config", "status.showUntrackedFiles", "no")
            untracked(repo)

        for number, dirty in enumerate((modified, staged, untracked, hidden_untracked)):
            with self.subTest(dirty.__name__):
                repo = self.repo(f"r{number}")
                dirty(repo)
                self.refused(repo, "dirty")
                done = self.built(repo, "--allow-dirty")
                head = self.git(repo, "rev-parse", "HEAD")
                self.assertIn(f"commit: {head} DIRTY", done.stdout)
                self.assertEqual(sorted(self.zips(repo)), ["api.zip", "sweep.zip"])

    def test_git_status_failure_refuses(self):
        repo = self.repo()
        (repo / ".git/index").write_bytes(b"not an index")
        for args in ((), ("--allow-dirty",)):
            self.refused(repo, "git status failed", *args)

    def test_an_ignored_go_file_counts_as_dirty(self):
        # status shows none of these, but go build would compile them.
        for number, (name, rules) in enumerate((
                ("backend/cmd/api/local.go", ".gitignore"),
                ("backend/internal/deep/er/local.go", ".gitignore"),
                ("backend/scratch/local.go", ".gitignore"),
                ("backend/cmd/api/local.go", ".git/info/exclude"))):
            with self.subTest(name=name, rules=rules):
                repo = self.repo(f"r{number}")
                pattern = "backend/scratch/" if "scratch" in name else "local.go"
                if rules == ".gitignore":
                    self.commit(repo, {".gitignore": f"dist/\n{pattern}\n"})
                else:
                    self.write(repo, {rules: pattern + "\n"})
                self.write(repo, {name: "package main\n"})
                self.assertEqual(self.git(repo, "status", "--porcelain", "--untracked-files=all"), "")
                self.refused(repo, "dirty")
                done = self.built(repo, "--allow-dirty")
                head = self.git(repo, "rev-parse", "HEAD")
                self.assertIn(f"commit: {head} DIRTY", done.stdout)
                self.assertEqual(sorted(self.zips(repo)), ["api.zip", "sweep.zip"])

    def test_an_ignored_file_of_any_type_in_a_source_tree_counts_as_dirty(self):
        embed = 'package main\n\nimport _ "embed"\n\n//go:embed settings.local\nvar greeting string\n'
        for number, (name, text, source) in enumerate((
                ("backend/cmd/api/settings.local", "embedded\n", {"backend/cmd/api/greeting.go": embed}),
                ("backend/cmd/api/default.pgo", "", {}),
                ("backend/cmd/api/local_arm64.s", "// assembler\n", {}),
                ("backend/internal/deep/er/data.bin", "x\n", {}),
                ("backend/vendor/example.com/dep/data.bin", "x\n", {}))):
            with self.subTest(name):
                repo = self.repo(f"r{number}")
                pattern = pathlib.PurePath(name).name
                self.commit(repo, source | {".gitignore": f"dist/\n{pattern}\n"})
                self.write(repo, {name: text})
                self.assertEqual(self.git(repo, "status", "--porcelain", "--untracked-files=all"), "")
                self.refused(repo, "dirty")
                if "vendor" not in name:  # a vendor directory without its list does not build
                    self.assertIn("DIRTY", self.built(repo, "--allow-dirty").stdout)

    def test_other_ignored_files_leave_the_tree_clean(self):
        repo = self.repo()
        self.commit(repo, {".gitignore": "dist/\n*.log\n*.s\n*.pgo\n/local.go\n"})
        self.write(repo, {"backend/notes.log": "x\n", "local.go": "package outside\n", "backend/scratch/a.s": "",
                          "backend/default.pgo": "", "backend/scripts/cmd/data.log": "x\n", "cmd/outside.log": "x\n"})
        self.assertEqual(self.git(repo, "status", "--porcelain", "--untracked-files=all"), "")
        self.assertNotIn("DIRTY", self.built(repo).stdout)

    def test_each_failing_git_command_refuses(self):
        repo = self.repo()
        # Each pattern is a bash glob over the whole argument list; quoted parts are literal.
        for pattern, message in (
                ('"rev-parse --show-toplevel"', "not a git repository"),
                ('"rev-parse HEAD"', "cannot read the commit"),
                ('"status "*', "git status failed"),
                ('"ls-files --others "*', "git ls-files failed"),
                ('"-C "*" ls-files -v"', "git ls-files failed")):
            path = self.shim("git", f'[[ "$*" == {pattern} ]] && exit 128')
            for args in ((), ("--allow-dirty",)):
                with self.subTest(pattern=pattern, args=args):
                    self.refused(repo, message, *args, PATH=path)

    def test_every_listed_type_of_ignored_build_input_counts_as_dirty(self):
        repo = self.repo()
        self.write(repo, {".git/info/exclude": "local.*\n"})
        for extension in INPUTS:
            with self.subTest(extension):
                path = repo / f"backend/cmd/api/local.{extension}"
                path.write_text("")
                self.assertEqual(self.git(repo, "status", "--porcelain", "--untracked-files=all"), "")
                self.refused(repo, "dirty")
                path.unlink()
        self.assertNotIn("DIRTY", self.built(repo).stdout)

    def test_hidden_index_entries_count_as_dirty(self):
        # status shows neither an edit to such a file nor the mark itself.
        source = "backend/cmd/api/greeting.go"
        edited = 'package main\n\nvar greeting = "edited"\n'
        for number, (marks, name, text) in enumerate((
                (("--assume-unchanged",), source, edited),
                (("--skip-worktree",), source, edited),
                (("--assume-unchanged", "--skip-worktree"), source, edited),
                (("--assume-unchanged",), source, None),
                (("--skip-worktree",), source, None),
                (("--assume-unchanged",), "outside.txt", "edited\n"),
                (("--skip-worktree",), "outside.txt", "edited\n"))):
            with self.subTest(marks=marks, name=name, edited=text is not None):
                repo = self.repo(f"r{number}")
                self.commit(repo, {"outside.txt": "x\n"})
                for mark in marks:
                    self.git(repo, "update-index", mark, name)
                if text:
                    self.write(repo, {name: text})
                self.assertEqual(self.git(repo, "status", "--porcelain", "--untracked-files=all"), "")
                self.refused(repo, "dirty")
                self.assertIn("DIRTY", self.built(repo, "--allow-dirty").stdout)

    def test_the_binary_is_stamped_with_the_lambda_tag(self):
        repo = self.repo()
        self.built(repo)
        for name in ("api", "sweep"):
            with zipfile.ZipFile(repo / f"backend/dist/{name}.zip") as archive:
                binary = archive.extract("bootstrap", self.dir / name)
            done = subprocess.run(["go", "version", "-m", binary], env=self.env, check=True, capture_output=True,
                                  text=True)
            self.assertIn("\tbuild\t-tags=lambda.norpc\n", done.stdout, done.stderr)
        for tag in ("other", "lambda.norpc,other"):
            with self.subTest(tag):
                path = self.shim("go", f'set -- "${{@/#lambda.norpc/{tag}}}"')
                self.refused(repo, "lacks -tags=lambda.norpc", PATH=path)

    def test_a_short_home_is_only_matched_as_a_directory(self):
        repo = self.repo()

        def greet(text):
            self.commit(repo, {"backend/cmd/api/greeting.go": f'package main\n\nvar greeting = "{text}"\n'})

        greet("at /root.go and /rootfs/x, ends at /root")
        for home in ("/root", "/root/", "/"):
            with self.subTest(home=home):
                self.built(repo, HOME=home)
        greet("at /root/x")
        for home in ("/root", "/root/"):
            with self.subTest(home=home):
                self.refused(repo, "api: the binary holds the local HOME path", HOME=home)

    def test_no_repository_refuses(self):
        repo = self.repo()
        shutil.rmtree(repo / ".git")
        self.refused(repo, "not a git repository", "--allow-dirty")

    def test_a_linked_worktree_builds(self):
        repo = self.repo()
        linked = self.dir / "linked"
        self.git(repo, "worktree", "add", "-q", str(linked))
        self.built(linked)

    def test_a_binary_not_stamped_as_this_clean_commit_is_refused(self):
        # A stand-in `go` that leaves the stamp out, or dirties the tree after the script looked.
        real = shutil.which("go")
        for number, (body, message) in enumerate((
                (f'exec "{real}" "${{@/#-buildvcs=true/-buildvcs=false}}"', "not stamped with this commit"),
                (f'[[ $1 == build ]] && echo x > late.txt\nexec "{real}" "$@"', "Go saw a dirty tree"))):
            with self.subTest(message):
                shim = self.dir / f"shim{number}"
                shim.mkdir()
                (shim / "go").write_text("#!/usr/bin/env bash\n" + body + "\n")
                (shim / "go").chmod(0o755)
                repo = self.repo(f"r{number}")
                self.refused(repo, message, PATH=f"{shim}{os.pathsep}{self.env['PATH']}")

    def test_compile_error_leaves_no_zip(self):
        for number, cmd in enumerate(("api", "sweep")):
            with self.subTest(cmd):
                repo = self.repo(f"r{number}")
                self.built(repo)
                self.commit(repo, {f"backend/cmd/{cmd}/broken.go": "package main\n\nfunc broken( {\n"})
                done = self.build(repo)
                self.assertNotEqual(done.returncode, 0)
                self.assertEqual(self.zips(repo), {})
                self.assertNotIn("commit:", done.stdout)

    def test_a_binary_holding_a_local_path_is_refused(self):
        repo = self.repo()
        paths = {"HOME": self.env["HOME"], "root": str(repo), "gomodcache": self.env["GOMODCACHE"],
                 "goroot": self.goroot, "gocache": self.gocache}
        for name, path in paths.items():
            with self.subTest(name):
                self.commit(repo, {"backend/cmd/sweep/greeting.go":
                                   f'package main\n\nvar greeting = "at {path}/x"\n'})
                self.refused(repo, f"sweep: the binary holds the local {name} path")

    def test_unknown_argument_exits_2(self):
        repo = self.repo()
        for args in (("--nope",), ("--allow-dirty", "extra"), ("",)):
            done = self.build(repo, *args)
            self.assertEqual(done.returncode, 2, done.stderr)
            self.assertIn("usage:", done.stderr)
        self.assertFalse((repo / "backend/dist").exists())


if __name__ == "__main__":
    unittest.main()

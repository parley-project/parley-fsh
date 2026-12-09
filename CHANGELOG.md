# Changelog

## 2.0.0 (unreleased)

### Added (2026-12-08: host keys and line editing for terminals that are not a computer's own)

- `trust-host HOST [PORT]` fetches an SSH server's host key, shows its fingerprint and, after a yes, adds it to the
  known_hosts file that `connect sftp` checks (`~/.ssh/known_hosts`; a hosted shell's own file, see
  `HostedSettings.knownHostsFile`). A changed key is never replaced. In a hosted shell `connect sftp` checks that
  file (a `knownHosts` setting is still refused) and, when the host key is what stopped it, says to use `trust-host`.
  Tests: `TrustHostTest`.
- An ssh session or web terminal with a pseudo terminal reads the line with the line editor, as the local `fsh`
  does: the arrow keys, Home and End, Ctrl-A and Ctrl-E, Ctrl-R, the history, completion and `set -o vi`. A command's
  question (`rm -i`, `trust-host`) is answered with the terminal's echo and backspace.

### Added (2026-12-08: hosted shell)

- `Console.hosted(HostedSettings)` makes a shell for a program that shows it to a person, a terminal in a web page,
  without the server's disk, programs or environment: it starts on an empty in-memory root (or the root it is given),
  has only the environment it is given, runs no program of the system (fsh's own utilities, scripts and `connect`ed
  file systems work), keeps no history file, and has no `kill`, `exec`, `ulimit`, `umask`, `enable`, `suspend`, `bind`,
  `edit`, `browse`, `view`, `cred`, `hostname`, `whoami` or `uname`. `connect` refuses the system's own disk, settings
  that name a file of the server and secret references other than `@prompt:`; process substitution, `~user` and the
  completion of users and PATH programs are off. Tests: `TestHostedConsole`.

### Added (2026-12-08: saved connections)

- `connect -save /where NAME` (short `-s`) saves the connection mounted at /where as `NAME`, and `connect NAME
  [name=value ...] [/where]` connects it again. A saved connection is a properties file in
  `~/.parley/fsh/connections/` (move the folder with `FSH_CONNECTIONS` or `-Dparley.fsh.connections.path`).
- A secret is never saved as a value: you are asked to save it as a keychain reference or to prompt each time.
  With no one to ask, or no keychain that can store it, nothing is saved.
- `connect -save` lists the saved connections; `connect -save -remove NAME` (`-s -r NAME`) removes one.
  `connect -save /where NAME -f FILE` saves to FILE only, and `connect -f FILE` alone reads the file system and path from it.

### Removed (2026-12-05: Loupe retired)

- `fsh --wait-for-debugger` and the `us.bringardner.fsh.spi.DebuggerProvider` plugin interface are gone. They existed
  only for fsh-loupe, and Loupe is retired in favour of the Debug Adapter Protocol (`fshdb --listen`, parley-fsh-dap).
  `--wait-for-debugger` is now an invalid option, as any option fsh does not know.

### Changed (2026-12-01: inherits parley-parent)

- The pom inherits parley-parent (the groupId stays `us.bringardner`), so the license, developer, scm and the
  `snapshots` and `release` profiles come from the parent, and the jar records its commit, project version and build
  time in `META-INF/parley/build-info/parley-fsh.properties`.
- The jar's `Automatic-Module-Name` is `us.bringardner.parley.fsh` (it was `us.bringardner.fsh`), the name the parent requires.

### Fixed (2026-11-29: exit disconnects the connections)

- When the shell ends (`exit`, end of a script or `-c`, end of a typed session, or SIGHUP/SIGTERM) it disconnects the
  file systems it connected, as `disconnect` does, so a remote one (sftp, ftp, ...) is closed properly instead of being
  dropped when the program ends. A connection that won't close doesn't keep the others from closing, and the shell
  waits at most 5 seconds for them, so an unreachable server can't keep it from ending.

### Changed (2026-11-29: read -t 0)

- `read -t 0` says there is input when the input is at its end, as bash does: an empty file and `/dev/null` are
  status 0 (they were 1), as a file with text, a here-string and a pipe that has data already were. A pipe or device
  is given a moment (up to 20 ms) to answer, as its answer comes from a read-ahead in the background.

### Changed (2026-11-29: stat asks only the file source)

- `stat` takes everything from the file source (size, times, permissions, owner), for a local file as for a connected
  one, and no longer looks at the local disk itself.

### Changed (2026-11-29: pwd -P on Windows)

- `pwd -P` writes the path with `/`, as every other path fsh shows (it wrote `\` on Windows), so `pwd` and `pwd -P` agree.

### Changed (2026-11-29: which says what fsh will run)

- `which` says what the shell will run, so `cmd=$(which NAME)` and then running `$cmd` runs the same thing. A program
  is its full path (on a connected file system too); a builtin, function, alias or keyword has no path and is its
  name. It looks the name up as the executor does, through the same code (`Programs`, with `type`'s order: alias,
  keyword, function, builtin, then the program): it follows the table of programs found before (`hash`, `hash -p`),
  skips a file on the PATH that can't run, uses the PATH's separator and PATHEXT, and finds a file of the current
  directory that fsh runs without `./`. `-a` prints every match. Exit status 1 if there is none.
- `type` and `command -v` use that same code for programs, so they too find the file of the current directory that fsh
  runs (they said "not found" for it) and honour `shopt checkhash` as the executor does.

### Changed (2026-11-29: the commands that handled only local files handle connected ones)

- `mkdir -m`, `stat` (the real permissions and owner), `cp` (a new file gets the source's mode), `ln -s` and
  `readlink` (the link's own text), `df` (the server's space, with sftp's `statvfs@openssh.com`) and `find`
  (`-perm`, `-user`, `-group`) work on files of a connected file system, as they do on local ones.
- New: `chown` and `chgrp` (`-R`, `-v`, `-c`) for local and connected files; names on a connected file system are
  looked up in its `/etc/passwd` and `/etc/group`, numbers are used as given. With `sudo` they reach files the
  person can't change (`sudo chown root:root /prod/etc/app.conf`).
- `chown` and `chgrp` give the file source the name (a number is the name too), and the file system settles who that is: a
  local file through the operating system, as before, a server through its own passwd and group files (the sftp
  provider now does this itself when a user or group has a name and no number). fsh no longer reads `/etc/passwd`.
- The commands ask the file source, not the local disk, for links, permission bits, owners, times, sizes, space and
  canonical paths, so a file of a local or a connected file system is treated the same: `ls -l` (links), `rm` of a
  link, `readlink`/`realpath`, `ln -s`, `chmod`, `mkdir -m`, `cp`'s mode, `truncate`, `cd -P`, `pwd -P`, globbing
  (GLOBSORT size/blocks/mtime/atime) and `test -r -w -x`. `chmod` of setuid, setgid or sticky says it can't, as it
  did on a connection. Still local, as the file source doesn't carry them: inode, device, link count, setuid and
  sticky bits, special file types, ctime, a file system's name and type (`df`), and local `chown NAME`.
- `bind -f` (and `$include` in an inputrc, and the startup `~/.inputrc`) and `which /path/name` read through the
  shell's file system, so they see files of a connected file system as `cat` does, not only local ones.
- `test -O`, `-G` and `-N` answer for files of a connected file system: the owner and group are compared with
  the user the file system says is logged in (`whoAmI()`), and `-N` compares the modified and access times.
- Not changed: `test -b -c -p -S -u -g -k` (device, pipe, socket, setuid, setgid, sticky) are false for files of a
  connected file system, as in bash for a test that isn't true; the file API doesn't carry those.

### Changed (2026-11-29: chmod on connected files)

- `chmod` changes the nine permission bits of files on a connected file system (sftp, ...), not only local
  files, so `sudo chmod o-r /prod/var/log/app.log` works with an elevated connection. setuid, setgid and
  sticky bits can't be set there and say so.

### Added (2026-11-29: sudo where the server wants a password)

- `sudo` on a connection whose server's `sudo` asks for a password: fsh asks (hidden, up to three times),
  or uses the connection's new setting `elevatePassword` (a password or a reference such as `@keychain:...`).
  The password goes to `sudo -S` on the server and stays in memory while the connection lasts (D28).

### Changed (2026-11-29: a system program given a connection's file says so)

- A program of the local system (`cat` where `fshutils` is off) given a path in a connection, with or
  without `sudo`, now says `cat is a program of the local system, so it can't reach /mx1 (shopt -s fshutils
  makes it fsh's own)` and returns 126, instead of the program's own "No such file or directory".

### Added (2026-11-28: sudo on connected file systems)

- **`sudo cmd`** and **`sudo sh -c 'line'`** reach the files of a connection that allows it with root's
  rights (D27). sftp connections allow it with the setting `elevate` (`true`, or the command to run on
  the server): fsh starts a second SFTP channel over the same SSH login with `sudo -n sftp-server`. The
  redirects of the line stay yours, as in bash. It needs the parley SSH library; JSch and MINA say they
  can't. Where no connection is involved `sudo` is the system's, as before.

### Changed (2026-11-27: logging through System.Logger only)

- **Native image**: parley-core no longer has `LogLevel` (Parley logs only through the JDK's
  `System.Logger`), so `--initialize-at-build-time` names only `us.bringardner.parley.logging`.

### Changed (2026-11-28: edit takes more than one file)

- `edit [--with NAME] FILE...` edits each file named, one after another (a pattern such as `*.xml`
  names every file it matches), as `vi a b` does. A file that can't be edited is reported and the
  rest are still edited; the status is the highest any of them gave. It works with the editor
  plugins and with the `$VISUAL`/`$EDITOR` fallback. `EditorProvider` gets a second method,
  `edit(ShellContext, List<EditRequest>)`, with a default that edits the files one after another
  (so existing plugins work as they are and Parley-Plugin-Api stays 1); an editor with an argument
  list overrides it to keep them in one session (vi: `:n`, `:N`, `:prev`, `:rew`, `:last`, `:args`,
  `:wn`).

### Added (2026-11-28: editor plugins for edit)

- **`EditorProvider`** (`us.bringardner.fsh.spi`, with `EditRequest`): a plugin editor that
  edits the file where it is, through its FileSource, and saves it itself. `edit --with NAME`
  uses one; otherwise `edit` uses the first that can run here, in the order of the plugin folders
  (the system folder before the user's), and `edit --list` lists them. A provider has no priority,
  and no setting names a preferred one: an alias (`alias edit='edit --with NAME'`) makes one the
  default. When none can run (a script, a pipe, no plugin) `edit` does what it did: `$VISUAL`, else
  `$EDITOR`, else `vi`, on a temporary copy. An editor that fails is not replaced by another.
  `plugins` lists the editors. The editor plugin that uses it is Scribe (its own repository).

### Changed (2026-11-28: safer save for the fallback edit)

- The fallback `edit` (`$VISUAL`/`$EDITOR`/`vi` on a temporary copy) locks the file on the server
  while it saves, saves by renaming a hidden file over it where the file system allows, and will
  not copy a file bigger than 64 MiB (`-Dparley.files.viewer.edit.maxBytes`). A file changed on the
  server since you began is not replaced unless you answer yes. Needs parley-files-viewer-tui's
  new `EditSession.writeBack(boolean)` (branch edit-fixes).

### Fixed (2026-11-27: edit keeps what was typed)

- `edit` of a file on a connected file system keeps the edited copy, and says where, when it can't
  be copied back: the editor exited with an error after you changed it, the copy back failed, or you
  answered no to replacing a file that changed on the server. It used to delete it. Needs
  parley-files-viewer-tui's `EditSession.keepCopy()` (branch edit-fixes).

### Changed (2026-11-14: Maven coordinates)

- Maven coordinates: `us.bringardner:fsh` → `us.bringardner:parley-fsh`, so the jars are
  `parley-fsh-VERSION.jar` and `parley-fsh-VERSION-PLATFORM.jar`. `fsh.jar`, the installers and
  the archives keep their names. The `fsh` and `build-native` scripts, `record-native-config.sh`,
  and `build-jlink.sh` and `build-msi.ps1` (which take fshdb's jar as `parley-fshdb-VERSION.jar`)
  look for the new names.

### Changed (2026-11-14: DelegatingFileSource's package)

- `DelegatingFileSource` is imported from `us.bringardner.parley.files`, where parley-files moved
  it (no change in behavior). Needs the parley-files branch delegating-filesource2.

### Changed (2026-11-14: TreeFile is DelegatingFileSource)

- The console, `ln`, `mv` and the tree tests use parley-files' `tree.DelegatingFileSource`, the
  new name of `tree.TreeFile` (no change in behavior). Needs the parley-files branch of the same
  name.

### Changed (2026-11-13: fshdb builds against parley-fsh-debug)

- `tools/build-installers-with-plugins.sh` and `tools/build-msi-with-plugins.ps1` install
  parley-fsh-debug before building fshdb (`--debug-repo`, `-DebugRepo`), instead of
  parley-fsh-studio and fsh-loupe: fshdb no longer builds against Fsh Studio. `--ide-repo`,
  `--loupe-repo`, `-IdeRepo` and `-LoupeRepo` are gone, and the release workflow checks out
  parley-fsh-debug in their place.

### Changed (2026-11-12: the installers install commands, not applications)

- fsh and fshdb are commands, not desktop applications, on every platform. The installers no
  longer carry fsh-ide and parley-files-viewer (each has an installer of its own, with its own
  Java runtime) and make no application, Start menu entry or application-menu entry:
  - **macOS**: a `.pkg` in place of the `.dmg` (`tools/build-macos-pkg.sh`, which replaces
    `tools/build-jpackage.sh`): `/usr/local/lib/parley/fsh`, with `fsh` and `fshdb` linked from
    `/usr/local/bin`, and `/usr/local/bin/fsh` added to `/etc/shells`. No `fsh.app`, no `Parley`
    folder in Applications.
  - **Linux** (`.deb`, `.rpm`): `/opt/fsh`, `/usr/bin/fsh` and `/usr/bin/fshdb` as before; no
    menu entries, icons or Parley menu folder.
  - **Windows** (`.msi`): `fsh.exe` and `fshdb.exe`; no Start menu folder. The installer now adds
    its folder to the system's `PATH` (it did not change `PATH` before).
- `tools/build-jlink.sh`: `--ide` and `--viewer` are gone (`--db` stays);
  `tools/build-installers-with-plugins.sh`: `--viewer-repo`, `--no-ide` and `--no-viewer` are gone
  (`--ide-repo` stays: fshdb builds against fsh-ide), and the macOS type is `pkg`;
  `tools\build-msi.ps1` and `tools\build-msi-with-plugins.ps1`: `-ViewerRepo`, `-NoIde`,
  `-NoViewer` and `-MenuGroup` are gone.

### Changed (2026-11-12: the native image's settings redone, To-Do 19.5)

- **Native image**: its settings no longer name fsh's or Parley's classes and files, so a rename can't
  leave a stale name behind (they still named `BjlLogger`). `tools/native-reflect.py` lists them from
  the jars as the image is built: every class, as before, and now every other file in the jars too
  (settings, `META-INF/services`, `version.properties`). What the JDK needs is recorded again, on
  GraalVM 25, into one `reachability-metadata.json` (it replaces the five `*-config.json` files);
  `tools/record-native-config.sh` records it.
- **Native image**: built with parley-logging: its `System.LoggerFinder` is in the image
  (`--initialize-at-build-time` for `us.bringardner.parley.logging` and `LogLevel`), which the build
  failed without.

### Fixed (2026-11-12)

- `build-native` (Linux, macOS, Windows) and the `fsh` scripts took `fsh-VERSION-PLATFORM.jar` (the
  keyboard library's jar, the newest in `target`) for fsh's jar, so the native image wasn't built
  ("Main entry point class 'us.bringardner.fsh.Console' neither found on classpath").

### Changed (2026-11-11: no logging level set at startup, To-Do 19.5)

- `Console.main` no longer sets `parley.log.level=WARN` when it isn't set: parley-logging's loggers
  now let only `WARN` and `ERROR` through when no `parley.log.level` covers them, so fsh, fsh-ide and
  the files viewers get the same default without setting anything. `-Dparley.log.level=DEBUG` (or
  `parley.log.level.<module>`) still shows more.

### Changed (2026-11-10: logging through System.Logger, To-Do 19.5)

- **parley-logging** (To-Do 19.5): fsh includes parley-logging, so what Parley's objects log is
  written by its `ParleyLogger` (`parley.log.file`); `Console.main` sets `parley.log.level=WARN` when
  it isn't set (with no level, Parley's objects would log everything).

### Changed (2026-11-06: parley-ssh on parley-iam)

- The embedded SSH tests (`FshShellFactoryTest`, `EmbeddedSignalsTest`) give their server a parley-iam user
  registry (`server.setUserRegistry`, a `FileUserRegistry` with the test user holding `shell` and `exec`):
  parley-ssh 2.0.0 logs in only users its registry knows, and `setPasswordAuthenticator` / `SshPrincipal` are gone.
  fsh's own code is unchanged.

### Added

- `fsh --wait-for-debugger [address:]port script [arguments]`: the script is started as
  `fsh script` starts it, and waits at that port for a debugger to attach before its first
  command (remote debugging: attach to a script). fsh has no debugger protocol of its own: a
  `us.bringardner.fsh.spi.DebuggerProvider` on the class path or in a plugin folder waits and
  attaches (fsh-loupe's, a Loupe debugger); without one the shell says so and ends with status 2.
  The debugger is told the script's status when it ends, however it ends (`exit` included).

- Watchpoints for debuggers: `DebugContext.variableRead(name, ctx)` and
  `variableWritten(name, ctx)` are told of each variable the script reads and each it sets or
  unsets (an array's name for its elements), and returning true stops the script there, as at a
  breakpoint, until the debugger lets it go on. Only the script's own reads and writes are told:
  not the lookups the shell makes to carry one out (what `x=1` replaces, a nameref followed, the
  attributes `declare` keeps). `ShellContext.peekVariable` reads a variable that way, without
  telling the debugger. fsh-ide uses them for its watchpoints.

- Run by parley-launcher: the build writes `META-INF/parley/launcher.list` into the jar (fsh's
  options and every jar it needs, with its SHA-256, by parley-launcher-maven-plugin) and attaches
  `fsh-VERSION-PLATFORM.jar`, the platform's keyboard library and `fshexec`, where `compile.sh`
  has built them.
- `fsh-VERSION-windows-x86_64.jar` (the `native-windows-x86_64` profile): `windows
ativekeyboard.dll`, rebuilt
  with `windowsmpile.cmd`, for parley-launcher to unpack on Windows. There is no `fshexec` there.
- Installers, each with fsh's own Java runtime (`tools/build-jlink.sh`): a disk image for macOS
  (`tools/build-jpackage.sh`: `fsh.app`, which opens a Terminal window running fsh from the
  Finder, with the command for a terminal in `fsh.app/Contents/app/fsh`), a `.deb` and an `.rpm` for Linux
  (`tools/build-linux-packages.sh`: `/opt/fsh`, `/usr/bin/fsh`, added to `/etc/shells`), and an
  `.msi` for Windows (`tools/build-msi.ps1`). `release-binaries.yml` builds them for a release,
  besides the native binaries. The installers carry plugins too, on fsh's class path: the jars
  `FSH_PLUGINS` names, else the file browser (parley-files-viewer-tui and its Lanterna plugin)
  from the Maven repository, else those in the plugin folders (for `browse`, `view`, `edit` and
  `search`). fsh finds each plugin class once, so
  the same plugin in a plugin folder as well isn't there twice.
- `build-native --builtin` (`macos/`, `linux/`, `windows/`): the native image with plugin jars
  built into it (`FSH_PLUGINS`, else the plugin folders' jars), since a native image can't load
  them at run time. The release's native binaries have the terminal file browser built in.

### Changed

- The terminal file browser is built into fsh: `browse`, `view`, `edit` and `search` are
  builtins (from parley-files-viewer-tui, which fsh now depends on; Parley's own terminal code,
  no UI library), so they work with no plugins installed and in every native image. Browsers from
  plugins (the Lanterna one, `browse --with lanterna`) are still found at run time; `plugins`
  lists only what plugins added. The installers carry only the Lanterna plugin, and
  parley-files-viewer-tui's library is built before fsh.

### Changed (needs a configuration change)

- **Property names** (Parley 2.0.0; the old names are no longer read): `fsh.*` is `parley.fsh.*`:
  `parley.fsh.native`, `parley.fsh.native.notice`, `parley.fsh.native.debug`, `parley.fsh.exec`,
  `parley.fsh.libdir`, `parley.fsh.spawn`, `parley.fsh.credentials.dialog`, `parley.fsh.argv0`, and those the
  native launcher passes, `parley.fsh.ignoredAtStart` and `parley.fsh.cfAbsent` (rebuild `fshexec` with the
  new `fshexec.c`). The build's `fsh.noKeychain`, `fsh.writeCommandsDoc` and `fsh.test.reportDir` are
  `parley.fsh.noKeychain`, `parley.fsh.writeCommandsDoc` and `parley.fsh.test.reportDir`.
- The parley-ssh shell is named with `parley.ssh.shellFactory`.

### Added

- **Plugins**: fsh loads the jars in its plugin folders as it starts (`/usr/local/lib/parley/fsh/plugins`,
  `/usr/local/lib/parley/plugins`, `~/.parley/fsh/plugins`, `~/.parley/plugins`, in that order; `fsh -r`
  leaves out the user's), with parley-core's `Plugins`. A plugin adds commands
  (`us.bringardner.fsh.spi.CommandProvider`; a builtin or an earlier plugin keeps its name), a browser
  (`us.bringardner.fsh.spi.BrowserProvider`), file systems, credential stores and JDBC drivers.
- `plugins`: the plugin folders, what was loaded from them, skipped or shadowed, and what that added.
- `browse [-1] [-c] [--with NAME] [DIR [DIR2]]`, `browse --list`: a file browser from a plugin, the one
  of the highest priority that can run here (a window when there is a display, else a terminal one).

### Changed

- **No "mount" in fsh's words or code** (fsh connects, as Linux mounts): `connect` and `disconnect` take a
  `PATH` (was `MOUNT_POINT`) and their messages say "connect"; `Console.mount` is `connectAt`,
  `getMountFactory` / `setMountFactory` are `getTree` / `setTree`, and the tree's `mount` / `unmount`
  are `connectAt` / `disconnectAt`. `TestMountedFactory` is `TestConnectionTree`.
- **The shell's file tree is parley-files'** (`us.bringardner.parley.files.tree`: `VirtualFileSourceFactory`,
  `TreeFile`, `LocalFiles`, moved there from `us.bringardner.fsh`), so the console browser on its own
  (pfv) has the same tree. Nothing else changes.
- **Raw mode turns IEXTEN off** in the keyboard library (`NativeKeyboard.cpp`, as `cfmakeraw`
  does): on macOS the terminal driver kept Ctrl-V and Ctrl-O for itself even in raw mode, so the
  line editor's Ctrl-V (the next key as it is) and Ctrl-O never worked there, nor Ctrl-V in the
  browser. Rebuild `libnativekeyboard` (`macos/compile.sh`, `linux/compile.sh`).
- **Connections** (connect, disconnect) are new code: a table of the shell's connections that
  is replaced, never changed, so a listing or a Tab completion that runs while a browser
  connects or disconnects sees it whole; and one kind of file for the shell's tree (`TreeFile`,
  in place of `RootFile`, `FileSourceDynamicProxy` and a proxy per file). `LocalFiles.of(file)` is
  the local file a file of the tree is (null for a connected file system's): what used to be
  `file instanceof FileProxy`.
- A connected file system is listed in the folder it's connected at, as a folder there: after
  `connect memory /mem`, `ls /`, `echo /*`, Tab completion and `cd /mem; cd ..; ls` show `mem` (it
  hides a local entry of the same name, and gives it back on disconnect). Before, `/mem` could be
  used but wasn't listed. A file system can be connected in another one (`connect memory
  /mem/a/more`), and `cd ..` goes back up through both.
- `connect` with no arguments lists the shell's connections (`/mem -> memory`), and `ls -l` shows
  what is connected at one, as it shows a link's target (`mem -> memory`,
  `sftp-build -> sftp tony@build:/home/tony`). A connection's time is its connected folder's (it
  showed Dec 31 1969).
- The keyboard, the terminal and the line editor are in **parley-term**, a new Parley module that fsh
  now depends on, so other Parley applications (the console file browser) share them:
  `us.bringardner.fsh.LineEditor` is `us.bringardner.parley.term.line.LineEditor`, Tab completion's
  `Completion.Result` and `Completion.Candidate` are parley-term's `Completions.Result` and
  `Completions.Candidate`, and the JNA terminal code (`jna.UnixOps` and `jna.WindowsOps`' keyboard
  and console part) is parley-term's `tty.jna`. `NativeKeyboard` keeps its methods and extends
  parley-term's `Keyboard`; the JNI library (`libnativekeyboard`) is unchanged and still the
  default, given to parley-term as its terminal. `parley.fsh.native.debug` also turns on
  `parley.term.native.debug`.
- `NativeKeyboard.rows()`: the terminal's height (with the JNI library, through JNA where it loads;
  else `$LINES`, else 24).

### Fixed

- A pipe stage's own variables are listed there: `set`, `declare -p`, `${!prefix*}`, completion
  and debuggers (`ShellContext.getVariables`) left out what a stage had set (or showed what it had
  unset), such as the variables of `cmd | while read ...; do ...; done`, though the stage itself
  read them correctly.
- An SSH server whose sessions are fsh (parley-ssh with `FshShellFactory`) now stops on SIGTERM, as
  a service manager stops it: fsh took the process's OS signals (TERM, INT, HUP ...) as soon as it
  loaded, so the server ignored them. The new system property `parley.fsh.osSignals=false` keeps
  fsh from taking them where it runs inside another program; `FshShellFactory` sets it. A session's
  `trap` no longer sees the server's signals.

## 1.1.0 (unreleased)

Needs swing-widgets 2.0.0.

### Changed

- fsh's own window (`ConsoleFrame`, opened when fsh has no terminal) has the gradient look of the
  other Parley applications, from swing-widgets' `GradientLook`. It is installed only when fsh opens
  that window, so a shell in a terminal never loads Swing for it.

## 1.0.0 (2026-10-21)

First release as fsh. Formerly BjlShell (`us.bringardner:bjl_shell`).

### Renamed
- Maven coordinates: `us.bringardner:bjl_shell` → `us.bringardner:fsh`.
- Packages: `us.bringardner.shell` → `us.bringardner.fsh`;
  the generated parser `us.bringardner.filesource.sh` → `us.bringardner.fsh.parser`
  (source folder `fssh/` → `generated/`).
- Classes: `FsshException` → `FshException`, `FsshList` → `FshList`.
- Command name `fssh` → `fsh` (`$0`, the `\s`/`\l` prompt escapes, error messages).
- History file `~/.fssh_history` → `~/.fsh_history`.
- Start-up file `~/.fsshrc` → `~/.fshrc`.
- Dependencies moved from the Bjl libraries to Parley: `parley-files`;
  `parley-files-ftp` and `parley-files-sftp` at run time only; `parley-files-jdbc`
  only with `-Pjdbc`. The unused `bjl_net_framework` dependency was dropped.

### Moved out
- The IDE (`us.bringardner.shell.ide`) moved to its own project,
  [fsh-ide](https://github.com/tony-bringardner/fsh-ide), with its images and
  spell-check dictionary. fsh no longer depends on the RSyntaxTextArea
  autocomplete/spellchecker libraries, JAXB or the full ANTLR tool (only
  `antlr4-runtime`).
- `DebugControlPanel.DebugController` is now `us.bringardner.fsh.DebugController`.

### Added
- `tools/build-jlink.sh`: fsh with a Java runtime of its own (`target/jlink/fsh`), cut down by
  jlink to the modules fsh uses, with a class cache from `tools/aot-training.sh` (AOT cache on
  JDK 25+, CDS archive before); `--package VERSION` makes a download of it.
- `tools/build-jpackage.sh`: installers of that build with jpackage (pkg or dmg on macOS, deb or
  rpm on Linux, or an app image).

### Changed
- `macos/fsh` and `linux/fsh` take `FSH_RUNTIME`: `jvm` runs the jar on Java even when there is a
  native image, `native` runs the native image (an error if none is built), and `auto` (or unset)
  chooses as before: the native image when it is as new as the jar.
- Runs on Java 11 or later (was Java 21), like the other components of the library: records,
  pattern matching, switch expressions and the Java 12-21 library methods were rewritten in Java 11
  terms, with no change in behaviour. The launchers pass `--enable-native-access` only to Java 17
  or later, which Java 11 doesn't start with (`java-options.sh`, `java-options.cmd`).
- All of `NativeKeyboard`'s native functions are also done through JNA (`us.bringardner.fsh.jna`:
  libc on macOS and Linux, kernel32 on Windows), so a system the JNI library (`macos/`, `linux/`,
  `windows/`) was not built for still has raw keys, the terminal's width, job control and, on Unix,
  starting programs with `posix_spawn` and passing descriptors. The JNI library is used when it is
  loaded, as before (and always in a native image); `-Dfsh.native=jna` uses JNA, `-Dfsh.native=jni`
  never. Only `fshexec` and the native image's launcher stay C. New dependency:
  `net.java.dev.jna:jna`. What every implementation must do is in `NATIVE-CONTRACT.md`.
- Releases carry a native binary for each platform as a separate download: macOS (Apple silicon
  and Intel), Linux (x86-64 and ARM64) and Windows (x64), built by
  `.github/workflows/release-binaries.yml` when a release is published. New:
  `windows/build-native.cmd`, `tools/package-native.sh`, `tools/package-native.ps1`.
- An interactive shell with limited native support (no keyboard and terminal library, or no
  `fshexec`) says so in one line before its first prompt, and `fsh --native-status` reports what
  was found, where it looked and why something did not load. `FSH_NATIVE_NOTICE=0` silences the
  line. The README has a "Native support" section on what each combination provides.
- The GUI console's workings are in `ConsoleIO`, which uses no UI toolkit, so consoles in
  other toolkits (JavaFX) can share them; `ConsolePanel` is now its Swing view. Its
  methods are unchanged.
- In the GUI console, a line typed while a script runs goes to the script's standard
  input, so `read` gets it (it used to wait for ever). Interrupting a thread waiting for
  that input ends the wait.
- The GUI console no longer waits on the UI for every write: output is decoded as UTF-8
  (a character split across writes, or a non-ASCII one written a byte at a time, is no
  longer garbled) and shown in batches. Debug messages it printed to `System.out` and
  its status labels are gone.

### Fixed
- On Linux a pipeline of programs could hang (`printf 'b\na\n' | sort | head -n 1`, about one
  time in 300): a program got the named pipe the next program's input was being opened on, so
  that program never saw the end of its input. A program now gets only its own descriptors, as
  on macOS (with glibc 2.34 or later; with an older one, as before).
- Code run as a string (`Console.executeScript(ShellContext, code)`, as fsh-ide, fshdb and jobs
  run scripts) lost its leading blank lines, so `$LINENO`, `BASH_LINENO` and error messages
  were too low by that many lines in a script that starts with blank lines. They're kept now.
- Inside a function, `ShellContext.getVariables()` gave `$0` as the function's name (`$0`
  itself expands to the script's, as in bash), so debuggers showed it. And
  `getAllPositionalParameters()` inserted the function's `$1 ...` in front of the script's (or
  failed with an index error when the script had fewer), which made a debugger's "set $1" change
  the script's parameters. It now returns `$0 $1 ...` as they expand: the script's `$0`, then the
  function's parameters.
- Inside a function, its `local` variables were missing from the shell's list of variables, and
  the outer values showed instead (a local that was `unset` still showed the global). So `set`,
  `declare -p`, `${!prefix*}`, completion and debuggers (fsh-ide's variables view, fshdb) didn't
  see them. `ShellContext.getVariables()` now includes them as names are looked up: the innermost
  function's local wins and an unset local hides the variable outside, as in bash.
- `connect FACTORY - PATH` reads its `name=value` settings from standard input separated by any
  white space; it split on single spaces, so two spaces or a tab between settings was an error
  (`Invalid arg =`).

### Still accepted
- `~/.fsshrc` is read when `~/.fshrc` doesn't exist.
- `#!fssh` scripts run as before.

### Action needed
- macOS: rebuild the native keyboard library with `macos/compile.sh`. The JNI
  function names changed with the package, so the old `libnativekeyboard.dylib`
  no longer links.
- Rename `~/.fssh_history` to `~/.fsh_history` to keep your history.

package us.bringardner.fsh.exec;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import us.bringardner.fsh.Argument;
import us.bringardner.fsh.Console;
import us.bringardner.fsh.Console.Option;
import us.bringardner.fsh.InteractiveInput;
import us.bringardner.fsh.NativeKeyboard;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.core.BaseThread;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;

/**
 * Programs: a command that is not a function or a builtin, found by its path or on $PATH.
 */
public final class Programs {

	private Programs() {
	}

	/** a program file that exists but may not be run (status 126) */
	static final class NotExecutable extends IOException {
		private static final long serialVersionUID = 1L;

		NotExecutable(String name) {
			super(name+": Permission denied");
		}
	}

	/** run name with args; status 127 (and bash's message) if there is no such program */
	/** a child of the shell itself ended: its SIGCHLD trap runs after this command */
	static void childEnded(ShellContext ctx) {
		if( !ctx.isIsolated() && !Console.IN_COMMAND_THREAD.get()) {
			int chld = us.bringardner.fsh.job.ProcessSignals.number("CHLD");
			if( chld > 0 && ctx.console.hasTrap(chld)) {
				ctx.console.queueSignal(chld);
			}
		}
	}

	/** cmd.exe's own commands: there is no program of the name to find, and they are run by cmd. */
	private static final java.util.Set<String> CMD_INTERNAL = new java.util.HashSet<>(java.util.Arrays.asList(
			"assoc", "break", "call", "cd", "chcp", "chdir", "cls", "color", "copy", "date", "del", "dir", "echo",
			"endlocal", "erase", "exit", "for", "ftype", "goto", "if", "md", "mkdir", "mklink", "move", "path",
			"pause", "popd", "prompt", "pushd", "rd", "rem", "ren", "rename", "rmdir", "set", "setlocal", "shift",
			"start", "time", "title", "type", "ver", "verify", "vol"));

	static int run(String name, List<String> args, ShellContext sc) throws IOException {
		FileSource exec = hashed(name, sc);
		// (found on PATH: an error names where, as bash's)
		boolean onPath = exec != null && !name.contains("/");
		if( exec == null ) {
			exec = inCurrentDirectory(name, sc);
		}
		if( exec != null ) {
			if( !exec.exists()) {
				// a remembered path (hash -p) that is not there
				sc.error(exec.getAbsolutePath()+": No such file or directory");
				return 127;
			}
			if( exec.isDirectory()) {
				// (as bash says it: found, but it cannot run)
				sc.error(name+": Is a directory");
				return 126;
			}
			if( !exec.canExecute()) {
				// (where it was found, as bash says it)
				throw new NotExecutable(onPath ? exec.getAbsolutePath() : name);
			}
			if( !isWindowsBatchFile(exec) && isFshScript(exec)) {
				Argument [] all = new Argument[args.size()+1];
				// ($0: the name it was run by, as bash)
				all[0] = new Argument(name);
				for (int i = 0; i < args.size(); i++) {
					all[i+1] = new Argument(args.get(i));
				}
				return sc.executeSubShell(exec, all);
			}
			String interpreter = missingInterpreter(exec, sc);
			if( interpreter != null ) {
				// (as bash says it: the system's error, after the shell's name)
				sc.stderr.println(sc.errorName()+": "+name+": "+interpreter+": bad interpreter: No such file or directory");
				return 126;
			}
			List<String> cmd = new ArrayList<>();
			cmd.add(exec.getAbsolutePath());
			cmd.addAll(args);
			return execute(cmd, sc);
		}
		if( name.contains("/")) {
			sc.error(name+": No such file or directory");
			return 127;
		}

		if( FileSourceFactory.isWindows() && !CMD_INTERNAL.contains(name.toLowerCase(java.util.Locale.ROOT))) {
			// not on the PATH and not one of cmd's own commands: as bash says it, and its status.
			// (Handing it to cmd gave cmd's message, "is not recognized as an internal or external
			// command", and status 1.)
			sc.error(name+": command not found");
			return 127;
		}

		if( sc.console.isHosted()) {
			// (nothing of the system is found on a PATH: see HostedSettings)
			sc.error(name+": command not found");
			return 127;
		}

		List<String> cmd = new ArrayList<>();
		cmd.add(name);
		cmd.addAll(args);
		if( FileSourceFactory.isWindows()) {
			// cmd /r name ... (dir, type and the like are cmd's own)
			FileSource shell = which("cmd", sc);
			cmd.add(0, "/r");
			cmd.add(0, shell != null ? shell.getAbsolutePath() : "cmd");
		}
		return execute(cmd, sc);
	}

	/** the #! interpreter a script names, if there is no such file (else null) */
	private static String missingInterpreter(FileSource exec, ShellContext sc) {
		byte [] head = new byte[256];
		int n = 0;
		try (java.io.InputStream in = exec.getInputStream()) {
			int r;
			while( n < head.length && (r = in.read(head, n, head.length-n)) > 0 ) {
				n += r;
			}
		} catch (IOException | RuntimeException e) {
			return null;
		}
		if( n < 3 || head[0] != '#' || head[1] != '!' ) {
			return null;
		}
		String line = new String(head, 2, n-2, java.nio.charset.StandardCharsets.UTF_8);
		int nl = line.indexOf('\n');
		line = (nl >= 0 ? line.substring(0, nl) : line).strip();
		if( line.isEmpty()) {
			return null;
		}
		String interpreter = line.split("[ \t]+")[0];
		try {
			return sc.getFileSource(interpreter).exists() ? null : interpreter;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	/** a program's (not text): ELF, Mach-O, a NUL in its first bytes */
	private static boolean binary(byte [] data) {
		if( data.length >= 4 ) {
			int magic = (data[0] & 0xff) << 24 | (data[1] & 0xff) << 16 | (data[2] & 0xff) << 8 | (data[3] & 0xff);
			if( magic == 0x7f454c46 || magic == 0xfeedface || magic == 0xfeedfacf || magic == 0xcefaedfe
					|| magic == 0xcffaedfe || magic == 0xcafebabe || magic == 0xbebafeca ) {
				return true;
			}
		}
		for(byte b : data) {
			if( b == 0 ) {
				return true;
			}
		}
		return false;
	}

	/**
	 * A .cmd or .bat file on Windows: cmd.exe's script, which Windows runs (a text file with no #! line is
	 * otherwise taken for a script of this shell, as bash does for one it can't exec)
	 */
	static boolean isWindowsBatchFile(FileSource exec) {
		if( !FileSourceFactory.isWindows()) {
			return false;
		}
		String name = exec.getName().toLowerCase(java.util.Locale.ROOT);
		return name.endsWith(".cmd") || name.endsWith(".bat");
	}

	/** #!fsh (or #!fssh, the name before): a script for this shell */
	private static boolean isFshScript(FileSource exec) throws IOException {
		byte [] data = exec.head(80);
		if( data.length < 2 || data[0] != '#' || data[1] != '!' ) {
			// no #!: a script for the shell that runs it (bash runs it itself), unless it is a program
			return !binary(data);
		}
		String first = new String(data).substring(2);
		int nl = first.indexOf('\n');
		if( nl < 0 ) {
			return false;
		}
		first = first.substring(0, nl).trim();
		return first.equals("fsh") || first.equals("fssh");
	}

	public static class StreamCopier extends BaseThread{
		InputStream in;
		OutputStream out;
		Throwable error;
		byte [] buffer = new byte[1024*10];
		ShellContext ctx;
		private final boolean closeIn;
		private final boolean closeOut;

		public StreamCopier(ShellContext ctx, InputStream in, OutputStream out,String name) {
			this(ctx, in, out, name, in != Console.System_in, true);
		}

		/**
		 * @param closeIn close the input when done. False when the input belongs to the shell.
		 * @param closeOut close the output when done (it is only flushed otherwise). False when the output belongs to the shell.
		 */
		public StreamCopier(ShellContext ctx, InputStream in, OutputStream out,String name, boolean closeIn, boolean closeOut) {
			this.ctx = ctx;
			this.in = in;
			this.out = out;
			this.closeIn = closeIn;
			this.closeOut = closeOut;
			setName(name);
		}

		@Override
		public void run() {
			started = running = true;
			try {
				int cnt = 0;
				if (in instanceof InteractiveInput) {
					// never block on typed input, so nothing is taken after the consumer is gone
					while(!stopping) {
						int avail = in.available();
						if( avail > 0 ) {
							cnt = in.read(buffer, 0, Math.min(avail, buffer.length));
							if( cnt < 0 ) {
								break;
							}
							out.write(buffer, 0, cnt);
							out.flush();
						} else {
							Thread.sleep(10);
						}
					}
				} else {
					while(!stopping && (cnt = in.read(buffer))>=0) {
						if( cnt > 0 ) {
							out.write(buffer, 0, cnt);
							out.flush();
							if( out instanceof java.io.PrintStream && ((java.io.PrintStream) out).checkError()) {
								// no one reads it any more (yes | head -1): the program's output is
								// closed, so it gets SIGPIPE, as under bash
								break;
							}
						}
					}
				}
			} catch (InterruptedException e) {
				// stopped
			} catch (Throwable e) {
				error = e;
			} finally {
				if( closeIn ) {
					try {
						in.close();
					} catch (Exception e2) {}
				}
				try {
					if( closeOut ) {
						out.close();
					} else {
						out.flush();
					}
				} catch (Exception e2) {}
			}

			running = false;
		}
	}

	public static class NativeStreamCopier extends BaseThread{
		NativeKeyboard in;
		OutputStream out;
		Throwable error;
		byte [] buffer = new byte[1024*10];
		private boolean echo;
		ShellContext ctx;

		public NativeStreamCopier(ShellContext ctx, NativeKeyboard in, OutputStream out,String name, boolean echo) {
			this.ctx = ctx;
			this.in = in;
			this.out = out;
			this.echo = echo;
			setName(name);
		}

		@Override
		public void run() {
			started = running = true;
			try {
				boolean isSystemOut = (out == Console.System_out) ;

				while(running && !stopping ) {
					// only read what was already typed, so nothing is taken after the process ends;
					// a stopped or background job does not read the keyboard
					int key = ctx.console.readsKeyboard(ctx) ? in.readTyped() : NativeKeyboard.KEY_NONE;
					if( key == NativeKeyboard.KEY_NONE ) {
						Thread.sleep(10);
						continue;
					}
					if( key < 0 || key == 4 ) {
						// end of input or Ctrl-D: the finally block closes the process's stdin
						break;
					}
					out.write(key);
					out.flush();
					// echo key to stdout
					if(!isSystemOut && echo ) {
						System.out.print((char)key);
					}
				}
			} catch (Throwable e) {
				error = e;
				stop();
			} finally {
				try {
					if( in == Console.System_in) {
						//Console.debugFrame.append("Can't close stdin. "+getName()+"\n");
					} else {
						//Console.debugFrame.append("Closing 01 in."+getName()+"\n");
						in.close();
						//Console.debugFrame.append("Closing 02 in."+getName()+"\n");
						//thread.interrupt();
						//Console.debugFrame.append("Closing 03 in."+getName()+"\n");
					}
				} catch (Exception e2) {}
				try {
					Console.close(ctx.console,out);
				} catch (Exception e2) {}

			}

			running = false;

		}

		@Override
		public void stop() {
			super.stop();
			try {
				//boolean isStdin = in == Console.System_in;
				//thread.interrupt();

				//Console.debugFrame.append("Stop closed stdin. "+getName()+"\n");
			} catch (Exception e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
		}


	}

	public static class ExternalProcess extends BaseThread{

		List<String> cmd;
		ShellContext ctx;
		int exitCode;
		Throwable error;
		private Process process;
		/** stopped in the foreground, it became a job of its own (see detach): the line goes on */
		volatile boolean detached;
		/** the status the line gets then: 128 + the signal that stopped it */
		volatile int detachedStatus;
		/** the job it became */
		private us.bringardner.fsh.job.ProgramJob ownJob;
		/** the shell ended it (its job was killed): bash says nothing of it */
		private volatile boolean killed;

		/** how it ended, as bash reports a signal that ended it (see SignalReport), or null */
		SignalReport.Ended ended(String text) {
			if( process instanceof NativeProcess && !((NativeProcess) process).isAlive() && !killed ) {
				NativeProcess np = (NativeProcess) process;
				return new SignalReport.Ended(np.pid(), np.termSignal(), np.coreDumped(), exitCode, text);
			}
			return null;
		}

		public ExternalProcess(List<String> cmd, ShellContext ctx) {
			this.cmd  = cmd;
			this.ctx = ctx;	

		}

		@Override
		public void run() {
			running = started = true;
			BaseThread sc1 = null;
			StreamCopier sc2 = null;
			StreamCopier sc3 = null;

			Object terminalUser = null;
			StdinFeeder feeder = null;
			ReadBack onFile = null;
			ProgramDescriptors fds = null;
			java.io.File report = null;
			us.bringardner.fsh.job.IJob job = ctx.job;
			// set -m in a script: a program the shell runs itself is a job (a process group with
			// the terminal), as in bash; it leaves for the job table if it is stopped
			us.bringardner.fsh.job.IJob scriptJob = null;
			if( job == null && !ctx.console.isInteractive && ctx.console.jobControl() && ctx.subshell == null
					&& !ctx.isIsolated() && NativeProcess.usable()) {
				Object text = ctx.getVariable("BASH_COMMAND");
				scriptJob = new us.bringardner.fsh.job.ProgramJob(new ShellContext(ctx.console), text == null ? String.join(" ", cmd) : text.toString());
				scriptJob.setState(us.bringardner.fsh.job.JobState.Running);
				job = scriptJob;
			}
			// a script's job had the terminal: the shell takes it back
			boolean reclaimTty = false;

			try {
				String name = cmd.get(0);
				List<String> program = cmd;
				if( ctx.programArgv0 != null && NativeKeyboard.helper() != null ) {
					// exec -a name: through the helper, which sets argv[0]
					program = new java.util.ArrayList<>(List.of(NativeKeyboard.helper(), "-0", ctx.programArgv0, "--"));
					program.addAll(cmd);
				}
				// with umask or ulimit set, through sh so the program gets them
				List<String> command = us.bringardner.fsh.commands.ProcessSettings.wrap(ctx, program);

				// as under bash, a program in the foreground uses the shell's terminal (and its
				// output and error files) itself, not through a pipe: vi, less and top work
				boolean tty = NativeKeyboard.terminal();
				boolean foreground = ctx.console.readsKeyboard(ctx);
				boolean inheritIn = tty && foreground && isKeyboard(ctx.stdin)
						// (an interactive shell reading a pipe: the program reads it itself, and what it
						// does not read stays for the shell, as with bash)
						|| ctx.stdin instanceof NativeKeyboard && Console.System_in instanceof us.bringardner.fsh.ProcessStdin
						&& !NativeKeyboard.inputIsTerminal();
				boolean inheritOut = isShellStream(ctx.stdout, Console.System_out);
				boolean inheritErr = isShellStream(ctx.stderr, Console.System_err);
				// with job control, as bash: the job's programs are a process group of their own,
				// which has the terminal while the job is in the foreground
				boolean absolute = new java.io.File(cmd.get(0)).isAbsolute();
				// (set -m in a script too: a job's programs are in its process group, as bash's)
				boolean grouped = job != null && absolute && (ctx.console.isInteractive ? NativeKeyboard.groupHelper() != null
						: ctx.console.jobControl() && (job.getProcessGroup() != 0 || (scriptJob != null && job == scriptJob)
								|| job instanceof us.bringardner.fsh.job.PipelineJob) && NativeKeyboard.helper() != null);
				// a local file as input: the program reads it itself, from where the shell is, and the
				// shell goes on from where the program left it (head -n 1 seeks back after its line)
				onFile = !inheritIn && absolute && ctx.stdin instanceof ReadBack && ((ReadBack) ctx.stdin).file() != null
						&& NativeKeyboard.helper() != null ? (ReadBack) ctx.stdin : null;
				// (where it can, the shell starts it in the group itself)
				boolean spawnGrouped = grouped && NativeProcess.usable();
				// the group gets the terminal: a foreground job's (in a script, grouped ones are
				// started with &, and bash's do not get it)
				boolean takesTerminal = foreground && (ctx.console.isInteractive || (scriptJob != null && job == scriptJob)
						|| job instanceof us.bringardner.fsh.job.PipelineJob);
				// (a pipeline's, once it is done: see Executor.pipe)
				reclaimTty = takesTerminal && (scriptJob != null && job == scriptJob);
				if( grouped && !spawnGrouped || onFile != null ) {
					List<String> run = new java.util.ArrayList<>();
					run.add(NativeKeyboard.helper());
					if( grouped && !spawnGrouped ) {
						run.add("-g");
						// (the group is set when it starts)
						run.add("0");
						run.add(takesTerminal ? "1" : "0");
					}
					if( onFile != null ) {
						report = java.io.File.createTempFile("fsh-", ".pos");
						run.add("-i");
						run.add(onFile.file().getAbsolutePath());
						run.add(String.valueOf(onFile.position()));
						run.add(report.getAbsolutePath());
					}
					run.add("--");
					run.addAll(command);
					command = run;
				} else if( tty && !foreground && ctx.console.isInteractive ) {
					// a job in the background: Ctrl-C and Ctrl-Z typed for the foreground are not for it
					command = ignoringTerminalSignals(command);
				}

				ProcessBuilder builder = new ProcessBuilder(command);
				// the shell's exported variables, not the JVM's (export X=1 and X=1 cmd reach the program)
				Map<String,String> env = builder.environment();
				env.clear();
				if( !ctx.programCleanEnvironment ) {
					env.putAll(ctx.console.programEnvironment(ctx));
					// $_ in its environment is the program's path, as bash puts it there
					env.put("_", name);
				}
				// the shell's descriptors above 2, and bytes that are not UTF-8 in its arguments or
				// environment: through the helper
				fds = ProgramDescriptors.of(ctx, ctx.stdin, ctx.stdout, ctx.stderr);
				List<String> options = new ArrayList<>(fds.options);
				// the signals it is to ignore, which Java does not pass on (trap '' INT; a job started
				// with & without job control ignores INT and QUIT)
				java.util.Set<Integer> ignored = ctx.console.ignoredSignals(ctx);
				if( ctx.job instanceof us.bringardner.fsh.job.BackgroundJob && ((us.bringardner.fsh.job.BackgroundJob) ctx.job).isIgnoreSignal(us.bringardner.fsh.ConsoleSignal.Interupt)) {
					ignored.add(INT);
					ignored.add(Math.max(3, us.bringardner.fsh.job.ProcessSignals.number("QUIT")));
				}
				if( !ignored.isEmpty()) {
					options.add("-I");
					options.add(ignored.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
				}
				List<String> helped = throughHelper(command, env, options);
				if( helped != null ) {
					builder.command(helped);
				}

				FileSource dir = ctx.console.getCurrentDirectory();
				java.io.File cwd = us.bringardner.parley.files.tree.LocalFiles.of(dir);
				if( cwd != null ) {
					builder.directory(cwd);
				}
				if( inheritIn ) {
					builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
				} else if( ctx.stdin instanceof us.bringardner.fsh.ProcessStdin ) {
					// the shell's own input (a pipe or a file): it reads it itself, as under bash
					builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
				} else if( onFile != null ) {
					// the helper opens it
				} else {
					// input the shell shares with it: what it does not read stays for the shell
					feeder = StdinFeeder.of(ctx.stdin);
					if( feeder != null ) {
						builder.redirectInput(feeder.fifo);
					}
				}
				if( inheritOut ) {
					ctx.stdout.flush();
					builder.redirectOutput(ProcessBuilder.Redirect.INHERIT);
				}
				if( inheritErr ) {
					ctx.stderr.flush();
					builder.redirectError(ProcessBuilder.Redirect.INHERIT);
				}
				// 2>&1 (one stream for both): one pipe, so what it writes stays in order, as in bash
				boolean together = !inheritOut && !inheritErr && KeptOpen.unwrap(ctx.stdout) == KeptOpen.unwrap(ctx.stderr);
				if( together ) {
					builder.redirectErrorStream(true);
				}
				if( tty && foreground && (inheritIn || inheritOut || inheritErr)) {
					terminalUser = new Object();
					if( job != null ) {
						job.addTerminalUser(terminalUser);
					}
					NativeKeyboard.lendTerminal(terminalUser);
				}
				long started = System.nanoTime();

				Process p;
				if( grouped ) {
					synchronized (job) {
						// the first program makes the group; the others of the job (a pipeline) join it
						if( spawnGrouped ) {
							p = NativeProcess.startInGroup(builder, job.getProcessGroup(), takesTerminal);
							if( job.getProcessGroup() != 0 && ((NativeProcess) p).group() != job.getProcessGroup()) {
								// (the job's group had ended: it leads a new one)
								job.setProcessGroup(((NativeProcess) p).group());
							}
						} else {
							List<String> args = new java.util.ArrayList<>(builder.command());
							// (after the outer helper's options, if any)
							args.set(args.indexOf("-g")+1, String.valueOf(job.getProcessGroup()));
							builder.command(args);
							p = NativeProcess.start(builder);
						}
						long group = job.getProcessGroup();
						if( group == 0 ) {
							group = p.pid();
							job.setProcessGroup(group);
						}
						if( !spawnGrouped ) {
							NativeKeyboard.processGroup(p.pid(), group);
						}
					}
				} else {
					// in a subshell with a process of its own: its child, as in bash
					us.bringardner.fsh.StandIn standIn = ctx.programsStandIn();
					p = standIn != null ? NativeProcess.start(builder, standIn) : NativeProcess.start(builder);
				}
				// stopped (Ctrl-Z), continued and signalled with its job
				if( job != null ) {
					job.addProcess(p);
				}
				process = p;
				fds.start();
				if( inheritIn || ctx.stdin instanceof us.bringardner.fsh.ProcessStdin ) {
					// the program reads the shell's input itself
				} else if( feeder != null ) {
					feeder.start();
				} else if( onFile != null ) {
					// the helper gives it the file itself (nothing is copied to it: a write to the pipe
					// it does not read would end the shell with SIGPIPE once it is gone)
				} else if( FileSourceFactory.isWindows() && ctx.stdin instanceof PipeInput ) {
					// an ssh session's input, which is shared with the programs through a named pipe where
					// there are any (StdinFeeder): not on Windows. A copier would take the lines queued
					// behind the program and lose them when it ends, so the program gets the end of its
					// input and the shell keeps what is queued.
					p.getOutputStream().close();
				} else if (ctx.stdin instanceof NativeKeyboard) {
					boolean echo = ctx.console.isOptionEnabled(Option.KeyboardEcho);
					sc1 = new NativeStreamCopier(ctx,(NativeKeyboard)ctx.stdin,p.getOutputStream(),name+" native",echo);
				} else {
					// stdin belongs to the shell (or to the redirect / pipe that opened it); only the process side is closed
					sc1 = new StreamCopier(ctx,ctx.stdin,p.getOutputStream(),name+" stdin",false,true);
				}

				// stdout and stderr belong to the shell; the copiers only flush them
				if( !inheritOut ) {
					sc2 = new StreamCopier(ctx,p.getInputStream(),ctx.stdout,name+" stdout",true,false);
				}
				if( !inheritErr && !together ) {
					sc3 = new StreamCopier(ctx,p.getErrorStream(),ctx.stderr,name+" stderr",true,false);
				}

				if( sc1 != null ) {
					sc1.start();
				}
				if( sc2 != null ) {
					sc2.start();
				}
				if( sc3 != null ) {
					sc3.start();
				}

				killed = false;
				while(!waitFor(p, grouped ? 50 : 100)) {
					if( !killed && ctx.getException() != null
							&& !(ctx.getException() instanceof us.bringardner.fsh.signal.SignalException && ((us.bringardner.fsh.signal.SignalException) ctx.getException()).afterProgram)) {
						// (not one its programs got themselves: they decide)
						// the job was interrupted, terminated or killed
						killed = true;
						terminate(p);
					}
					int stop = grouped ? NativeKeyboard.stopSignal(p.pid()) : 0;
					if( stop != 0 && job.getState() == us.bringardner.fsh.job.JobState.Running ) {
						// Ctrl-Z (or reading the terminal in the background): the job stops, as in bash
						String how = String.valueOf(us.bringardner.fsh.job.ProcessSignals.name(stop));
						if( terminalUser != null && ctx.console.isInteractive ) {
							// after the terminal's ^Z
							Console.System_out.println();
							Console.System_out.flush();
						}
						if( ownJob == null && (job instanceof us.bringardner.fsh.job.ForgroundJob && ctx.console.isInteractive
								|| (scriptJob != null && job == scriptJob)) && ctx.subshell == null && !ctx.isIsolated()) {
							// a program the line runs itself: it is a job of its own, as in bash
							job = detach(job, p, how, stop, terminalUser);
						} else {
							job.programStopped(p, how);
						}
					}
				}
				exitCode = p.exitValue();
				childEnded(ctx);
				if( job != null && ctx.getException() instanceof us.bringardner.fsh.signal.SignalException && ((us.bringardner.fsh.signal.SignalException) ctx.getException()).afterProgram
						&& exitCode != ((us.bringardner.fsh.signal.SignalException) ctx.getException()).exitCode()) { us.bringardner.fsh.signal.SignalException se = (us.bringardner.fsh.signal.SignalException) ctx.getException();
					// it got the job's signal and did not die of it: the job goes on (bash's wait_sigint)
					job.programSurvived(se);
				}

				// the process has exited, wait for the rest of its output
				drain(sc2);
				drain(sc3);
				fds.finish();
				if( feeder != null ) {
					feeder.finish();
					feeder = null;
				}
				if( onFile != null ) {
					// where the program left the file
					String pos = java.nio.file.Files.readString(report.toPath()).trim();
					if( !pos.isEmpty()) {
						onFile.seek(Long.parseLong(pos));
					}
				}

				if( terminalUser != null && job != null && exitCode == 128+INT && (grouped || Console.interruptTypedSince(started))) {
					// Ctrl-C ended it: as bash, the rest of the command line does not run
					NativeKeyboard.reclaimTerminal(terminalUser);
					Console.System_out.println();
					Console.System_out.flush();
					job.signalJob(INT);
				}

			} catch (Throwable e) {
				exitCode = 1;
				error = e;
			} finally {
				if( reclaimTty ) {
					NativeKeyboard.ttyTo(0);
				}
				if( report != null ) {
					report.delete();
				}
				if( fds != null ) {
					fds.finish();
				}
				if( feeder != null ) {
					// it did not start, or failed
					feeder.finish();
				}
				if( terminalUser != null ) {
					NativeKeyboard.reclaimTerminal(terminalUser);
					if( job != null ) {
						job.removeTerminalUser(terminalUser);
					}
				}
				if( process != null && job != null ) {
					job.removeProcess(process);
				}
				if( ownJob != null ) {
					ownJob.ended(exitCode);
				}
				try {sc1.stop();}catch (Throwable e) {}
				try {sc2.stop();}catch (Throwable e) {}
				try {sc3.stop();}catch (Throwable e) {}
			}

			running = false;

		}

		private static final int INT = Math.max(2, us.bringardner.fsh.job.ProcessSignals.number("INT"));

		/**
		 * p, stopped (how, by signal stop) in the foreground, leaves the command line's job (line)
		 * for one of its own, stopped, in the job table: the line goes on with 128 + stop, as in bash.
		 * @return its job
		 */
		private us.bringardner.fsh.job.IJob detach(us.bringardner.fsh.job.IJob line, Process p, String how, int stop, Object terminalUser) {
			Object text = ctx.getVariable("BASH_COMMAND");
			us.bringardner.fsh.job.ProgramJob own = new us.bringardner.fsh.job.ProgramJob(new ShellContext(ctx.console),
					text == null ? String.join(" ", cmd) : text.toString());
			long group = line.getProcessGroup();
			line.removeProcess(p);
			own.addProcess(p);
			own.setProcessGroup(group);
			if( terminalUser != null ) {
				line.removeTerminalUser(terminalUser);
				own.addTerminalUser(terminalUser);
				NativeKeyboard.reclaimTerminal(terminalUser);
			}
			us.bringardner.fsh.job.JobManager jm = ctx.console.jobManager;
			jm.addJob(own);
			own.setPid((int) p.pid());
			jm.startedWithJobControl(own);
			own.setState(us.bringardner.fsh.job.JobState.Running);
			own.start();
			own.stopJob(how);
			if( ctx.console.isInteractive ) {
				// (said at once, as bash says it; a script's jobs says it)
				Console.System_err.println(jm.describe(own, false));
				Console.System_err.flush();
			}
			own.setStopNoticeDue(false);
			ownJob = own;
			// what ends it from now on is its job's
			ctx = own.getShellContext();
			detachedStatus = 128+stop;
			detached = true;
			return own;
		}

		/** the shell's own keyboard */
		private static boolean isKeyboard(java.io.InputStream in) {
			return in instanceof NativeKeyboard || Console.isKeyboard(in);
		}

		/** the stream is the shell's own standard output (or error), not a pipe or a file it opened */
		private static boolean isShellStream(java.io.OutputStream out, java.io.PrintStream shells) {
			out = KeptOpen.unwrap(out);
			return out != null && (out == shells || out == System.out && shells == Console.System_out || out == System.err && shells == Console.System_err);
		}

		/** cmd with SIGINT, SIGQUIT and SIGTSTP ignored (as bash's other process groups do not get them) */
		private static List<String> ignoringTerminalSignals(List<String> cmd) {
			if( FileSourceFactory.isWindows()) {
				return cmd;
			}
			List<String> ret = new java.util.ArrayList<>();
			ret.add("/bin/sh");
			ret.add("-c");
			ret.add("trap '' INT QUIT TSTP; exec \"$@\"");
			ret.add("sh");
			ret.addAll(cmd);
			return ret;
		}

		private static boolean waitFor(Process p, long millis) {
			try {
				return p.waitFor(millis, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				// requests to stop arrive through the ShellContext
				return !p.isAlive();
			}
		}

		private static void terminate(Process p) {
			p.descendants().forEach(ProcessHandle::destroy);
			p.destroy();
			if( !waitFor(p, 2000)) {
				p.descendants().forEach(ProcessHandle::destroyForcibly);
				p.destroyForcibly();
			}
		}

		/**
		 * Wait until a copier reaches the end of the process output, unless the job is being stopped.
		 */
		private void drain(StreamCopier copier) {
			while(copier != null && copier.isAlive() && ctx.getException() == null) {
				try {
					copier.join(100);
				} catch (InterruptedException e) {
				}
			}
		}

	}

	public static int execute(List<String> cmd, ShellContext ctx) throws IOException {
		int ret = 0;
		if( ctx.console.isHosted() && cmd != null && !cmd.isEmpty()) {
			// a hosted shell runs no program of the system it is on (HostedSettings)
			ctx.error(cmd.get(0)+": programs of the system can't be run in this shell");
			return 126;
		}
		if(cmd!=null && cmd.size()>0) {
			ExternalProcess ep = new ExternalProcess(cmd, ctx);
			ep.setName(cmd.get(0));
			ep.start();

			// ExternalProcess ends the process itself when the job is stopped, so always wait for it
			// (unless it became a job of its own)
			while(ep.isAlive() && !ep.detached) {
				try {
					ep.join(100);
				} catch (InterruptedException e) {
				}
			}

			if( ep.detached ) {
				return ep.detachedStatus;
			}
			ret =  ep.exitCode;
			Object text = ctx.getVariable("BASH_COMMAND");
			SignalReport.Ended ended = ep.ended(text == null ? String.join(" ", cmd) : text.toString());
			if( ended != null ) {
				// (a pipe stage's: its pipeline says it, see Executor.pipe; a job's or coproc's runs
				// on a thread of its own, and is not in the foreground: wait says it)
				ctx.lastProgram = ended;
				if( !ctx.isIsolated() && !Console.IN_COMMAND_THREAD.get()) {
					SignalReport.report(ctx, List.of(ended));
				}
			}
			// a command that ran and failed has said why itself; one that could not run has not
			if( ep.error!=null) {
				String msg = ""+ep.error.getMessage();
				if( msg.contains("error=2,") || msg.contains("error: 2 ")) {
					// as in bash
					ctx.error(cmd.get(0)+": command not found");
					ret = 127;
				} else {
					ctx.error(cmd.get(0)+": "+msg);
				}
			}
		} 

		return ret;

	}

	/**
	 * A program a name can run: the file, and its path as which and type say it (PATH's directory as written,
	 * then /name; the name itself when it has a slash).
	 */
	public static final class Program {
		public final FileSource file;
		public final String shown;
		/** false for a file of the name that exists and may not be run (status 126) */
		public final boolean canRun;

		Program(FileSource file, String shown, boolean canRun) {
			this.file = file;
			this.shown = shown;
			this.canRun = canRun;
		}
	}

	/**
	 * The programs name can run, in the order they are found: the one place that looks for a program, which
	 * the executor, which, type and command all use, so that what they say is what runs.
	 * A name with a slash is that file (if there is one). Otherwise the directories of PATH, in order (an empty
	 * one is the current directory), each tried with the extensions of PATHEXT: the first that can run, or every
	 * one when all. When none can run, the first file of that name, which then says Permission denied.
	 * Not the table of programs found before (see remembered) and not the current directory (see resolve).
	 */
	public static List<Program> programs(String name, ShellContext ctx, boolean all) throws IOException {
		List<Program> ret = new ArrayList<>();
		if( name.contains("/")) {
			FileSource file = ctx.getFileSource(name);
			if( file.exists()) {
				ret.add(new Program(file, name, file.canExecute()));
			}
			return ret;
		}
		FileSourceFactory factory = ctx.getFileSource(".").getFileSourceFactory();
		String [] exts = new String[0];
		Object tmpExt = ctx.getEvironmentVariable("PATHEXT");
		if( tmpExt!=null) {
			exts = tmpExt.toString().split(""+factory.getPathSeparatorChar());
		}
		Object pathVar = ctx.getVariable("PATH");
		// (as bash: the first one that can run; else the first file of that name)
		Program notExecutable = null;
		// (no PATH, or an empty part of it: the current directory, as bash's)
		for(String dir : (pathVar == null ? "" : ""+pathVar).split(""+factory.getPathSeparatorChar(), -1)) {
			String d = dir.isEmpty() ? "." : dir;
			FileSource file = findExecutable(name, d, exts, ctx);
			if( file != null && file.isFile()) {
				String shown = (d.endsWith("/") ? d : d+"/")+file.getName();
				if( file.canExecute()) {
					ret.add(new Program(file, shown, true));
					if( !all ) {
						return ret;
					}
				} else if( notExecutable == null ) {
					notExecutable = new Program(file, shown, false);
				}
			}
		}
		if( ret.isEmpty() && notExecutable != null ) {
			ret.add(notExecutable);
		}
		return ret;
	}

	/**
	 * A file of the name in the current directory: fsh runs it without ./ (bash does not), but a restricted shell
	 * runs only what PATH finds. Null when there is none, or the name has a slash.
	 */
	static FileSource inCurrentDirectory(String name, ShellContext ctx) throws IOException {
		if( name.contains("/") || ctx.console.restricted ) {
			return null;
		}
		FileSource here = ctx.getFileSource(name);
		return here.exists() && here.isFile() ? here : null;
	}

	/**
	 * What fsh runs for name as a program, as the executor looks (without the table of programs found before, see
	 * remembered): programs, then the file of the name in the current directory when there is none.
	 */
	public static List<Program> resolve(String name, ShellContext ctx, boolean all) throws IOException {
		List<Program> ret = programs(name, ctx, all);
		if( ret.isEmpty()) {
			FileSource here = inCurrentDirectory(name, ctx);
			if( here != null ) {
				ret.add(new Program(here, "./"+name, here.canExecute()));
			}
		}
		return ret;
	}

	/**
	 * The shell's table of the programs it has found (hash) for name: {path, int[] {hits}}, or null when it has none
	 * (or, with shopt checkhash, the remembered file is gone). count: this is a use of it, so it is counted.
	 */
	public static Object [] remembered(String name, ShellContext ctx, boolean count) throws IOException {
		Object [] known = ctx.console.hashTable.get(name);
		if( known == null ) {
			return null;
		}
		// (as bash: the remembered path is used, unless shopt checkhash finds it gone)
		if( !ctx.getFileSource(""+known[0]).exists() && us.bringardner.fsh.Glob.option(ctx, "checkhash")) {
			return null;
		}
		if( count ) {
			((int []) known[1])[0]++;
		}
		return known;
	}

	/**
	 * @return the program name runs (a path, or found in PATH), or null: through the shell's table of the programs
	 * it has found (hash): a remembered one that is still there is used (and counted); one found on PATH is remembered.
	 */
	public static FileSource hashed(String name, ShellContext ctx) throws IOException {
		if( name.contains("/")) {
			return which(name, ctx);
		}
		// (a pipe stage or job is a subshell: what it finds and uses is its own, as in bash)
		boolean own = !ctx.isIsolated();
		Object [] known = remembered(name, ctx, own);
		if( known != null ) {
			return ctx.getFileSource(""+known[0]);
		}
		FileSource ret = which(name, ctx);
		if( ret != null && own && ret.canExecute()) {
			ctx.console.hashTable.put(name, new Object[] {ret.getAbsolutePath(), new int[] {1}});
		}
		return ret;
	}

	/** the first program name runs (see programs), or null */
	public static FileSource which(String execName, ShellContext ctx) throws IOException {
		List<Program> found = programs(execName, ctx, false);
		return found.isEmpty() ? null : found.get(0).file;
	}

	private static FileSource findExecutable(String execName,String path, String[] exts,ShellContext ctx) throws IOException {
		FileSource file = null;
		FileSource dir = ctx.getFileSource(path);
		if( dir.exists()) {
			file = dir.getChild(execName);
			if( file.exists()) {
				return file;
			}
			for(String ext : exts) {
				file = dir.getChild(execName+ext);
				if( file.exists()) {
					return file;
				}
			}
		}
		return null;
	}


	/**
	 * command run through the helper, with options (ProgramDescriptors') and with -r when it or
	 * env has bytes that are not UTF-8 (which Java would pass as ?): the arguments, and the
	 * variables that have such bytes, written with %XX for the helper to make bytes again. Null
	 * when there is nothing for the helper to do, or no helper.
	 */
	static List<String> throughHelper(List<String> command, Map<String,String> env, List<String> options) {
		String helper = NativeKeyboard.helper();
		boolean raw = command.stream().anyMatch(Programs::hasRawBytes)
				|| env.entrySet().stream().anyMatch(e -> hasRawBytes(e.getKey()) || hasRawBytes(e.getValue()));
		if( helper == null || !raw && options.isEmpty() || !new java.io.File(command.get(0)).isAbsolute()) {
			// (a name not found on the PATH: Java's error says command not found)
			return null;
		}
		List<String> ret = new java.util.ArrayList<>(List.of(helper));
		ret.addAll(options);
		if( !raw ) {
			ret.add("--");
			ret.addAll(command);
			return ret;
		}
		ret.add("-r");
		for(java.util.Iterator<Map.Entry<String,String>> it = env.entrySet().iterator(); it.hasNext(); ) {
			Map.Entry<String,String> e = it.next();
			if( hasRawBytes(e.getKey()) || hasRawBytes(e.getValue())) {
				ret.add("-e");
				ret.add(percent(e.getKey()+"="+e.getValue()));
				it.remove();
			}
		}
		ret.add("--");
		for(String arg : command) {
			ret.add(percent(arg));
		}
		return ret;
	}

	private static boolean hasRawBytes(String s) {
		return s != null && s.chars().anyMatch(c -> us.bringardner.fsh.RawUtf8.isEscape((char) c));
	}

	/** s's bytes, with % and those that are not ASCII written %XX */
	private static String percent(String s) {
		StringBuilder ret = new StringBuilder();
		for(byte b : us.bringardner.fsh.RawUtf8.toBytes(s)) {
			int v = b & 0xff;
			if( v == '%' || v >= 0x80 ) {
				ret.append(String.format("%%%02X", v));
			} else {
				ret.append((char) v);
			}
		}
		return ret.toString();
	}
}

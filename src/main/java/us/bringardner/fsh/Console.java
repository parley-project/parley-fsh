package us.bringardner.fsh;

import java.awt.GraphicsEnvironment;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Stack;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;

import us.bringardner.fsh.signal.OsSignals;
import us.bringardner.fsh.signal.OsSignals.Sig;
import us.bringardner.fsh.ShellContext.LoopControl;
import us.bringardner.fsh.commands.*;
import us.bringardner.fsh.job.ForgroundJob;
import us.bringardner.fsh.job.IJob;
import us.bringardner.fsh.job.JobManager;
import us.bringardner.fsh.job.JobState;
import us.bringardner.fsh.job.ProcessSignals;
import us.bringardner.fsh.signal.ExitException;
import us.bringardner.fsh.signal.FshException;
import us.bringardner.fsh.signal.LoopControlException;
import us.bringardner.parley.core.BuildInfo;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.sftp.ElevatableFileSourceFactory;
import us.bringardner.parley.files.tree.VirtualFileSourceFactory;
import us.bringardner.parley.term.line.LineEditor;
import us.bringardner.swing.gradient.GradientLook;

public class Console extends SignalEnabledThread {

	/** umask and ulimit settings, as the commands that made them (see commands.ProcessSettings) */
	public final List<String> processSettings = new CopyOnWriteArrayList<>();
	/** ulimit -n's soft limit once set (-1: not set): the shell's own descriptors are below it */
	public volatile int openFilesLimit = -1;

	/** functions with the trace attribute (declare -ft): the DEBUG and RETURN traps run in them */
	public final java.util.Set<String> tracedFunctions = ConcurrentHashMap.newKeySet();

	/** pushd's stack below the current directory, oldest first */
	public final List<String> dirStack = new CopyOnWriteArrayList<>();

	/** the umask (null until umask asks the system for it) */
	public volatile Integer umask;

	/** the name [ is registered under */
	public static final String BRACKET_TEST = "__bracket_test";

	/** builtins turned off with enable -n: the name runs a program (or nothing) instead */
	public final java.util.Set<String> disabledBuiltins = ConcurrentHashMap.newKeySet();

	/**
	 * fsh's own versions of programs a system usually has (cat, grep, sed, wget, ...). One is a
	 * builtin where the system has no such program (all of them on Windows; tac and wget on macOS),
	 * after enable name, or, all of them, with shopt -s fshutils: so a script can have the same
	 * commands, with the same options, on every system.
	 */
	public static final java.util.Set<String> UTILITIES = new java.util.concurrent.ConcurrentSkipListSet<>();

	/** the utilities macOS has no program for */
	private static final java.util.Set<String> NOT_ON_MACOS = java.util.Set.of("tac", "wget");

	/** the shopt option that makes all of the utilities builtins */
	public static final String FSHUTILS = "fshutils";

	/** utilities turned on one at a time with enable name */
	public final java.util.Set<String> enabledUtilities = ConcurrentHashMap.newKeySet();

	/** true when the system has no program for the utility name, so fsh's is the builtin */
	public static boolean systemLacks(String name) {
		return FileSourceFactory.isWindows() || isMacos() && NOT_ON_MACOS.contains(name);
	}

	/** whether the builtin registered as key (BRACKET_TEST for [) is on */
	public boolean isEnabled(String key) {
		if( disabledBuiltins.contains(key)) {
			return false;
		}
		if( UTILITIES.contains(key)) {
			// (a hosted shell has no programs of a system: the utilities are always fsh's own)
			return hosted != null || systemLacks(key) || enabledUtilities.contains(key) || Boolean.TRUE.equals(getShellOptions().get(FSHUTILS));
		}
		return true;
	}

	/** enable key (on) or enable -n key */
	public void setEnabled(String key, boolean on) {
		if( on ) {
			disabledBuiltins.remove(key);
			if( UTILITIES.contains(key)) {
				enabledUtilities.add(key);
			}
		} else {
			disabledBuiltins.add(key);
			enabledUtilities.remove(key);
		}
	}

	/** true when fsh is running on macOS */
	public static boolean isMacos() {
		return System.getProperty("os.name", "").toLowerCase().startsWith("mac");
	}

	/** the builtin named name, or null (none, or it is off: enable -n, or a utility not turned on) */
	public Constructor<? extends ShellCommand> builtin(String name) {
		if( name.equals("[")) {
			// ([ is test's other name)
			name = BRACKET_TEST;
		}
		HostedSettings h = hosted;
		if( h != null && h.disables(name)) {
			// (a hosted shell does not have it: see HostedSettings)
			return null;
		}
		return isEnabled(name) ? commands.get(name) : null;
	}

	/** set once for a hosted shell (see {@link #hosted(HostedSettings)}) */
	private volatile HostedSettings hosted;

	/** the settings of a hosted shell, or null for the shell of a system's own terminal */
	public HostedSettings hostedSettings() {
		return hosted;
	}

	/** true for a hosted shell: no local disk, programs or environment (see {@link HostedSettings}) */
	public boolean isHosted() {
		return hosted != null;
	}

	/**
	 * A shell inside another program (a terminal in a web page) that does not reach the system it
	 * runs on: it starts on the settings' root, has only the settings' environment, runs no
	 * program of the system and writes no history file. Not started: give it its streams and
	 * keyboard, then {@link #start()}.
	 *
	 * @since 2.0.1
	 */
	public static Console hosted(HostedSettings settings) throws IOException {
		Console c = new Console();
		c.becomeHosted(settings);
		return c;
	}

	private void becomeHosted(HostedSettings settings) throws IOException {
		FileSource root = settings.root() != null ? settings.root() : HostedSettings.newMemoryRoot();
		// (before anything else the shell can run: the server's environment goes, and its variables)
		environmentVariables.clear();
		for(Map.Entry<String, String> e : settings.environment().entrySet()) {
			environmentVariables.put(e.getKey(), e.getValue());
		}
		variables.remove(PATH);
		variables.remove(VARIABLE_HISTFILE);
		tree = new VirtualFileSourceFactory(root);
		for(Map.Entry<String, FileSource> m : settings.mounts().entrySet()) {
			if( !tree.connectAt("/"+m.getKey(), m.getValue()) ) {
				throw new IOException("Can't connect "+m.getValue()+" at /"+m.getKey());
			}
		}
		String home = settings.environment().getOrDefault("HOME", "/");
		environmentVariables.putIfAbsent("HOME", home);
		FileSource start = tree.createFileSource(home);
		if( !start.exists() ) {
			start = tree.createFileSource("/");
		}
		homeDir = start;
		tree.setCurrentDirectory(start);
		variables.put(VARIABLE_PWD, start.getAbsolutePath());
		historyFromEnvironment = false;
		hosted = settings;
	}

	/** $_: the last argument of the last simple command */
	/** $_ (at the start, the shell's path from the environment's _, as bash's) */
	public volatile String lastArgument = System.getenv("_") != null ? System.getenv("_") : System.getProperty("parley.fsh.argv0", "");

	public static class FileDiscriptor {

		/** the source of a copy of another descriptor (exec 3>&1): closing the copy leaves the stream open */
		public static final Object SHARED = new Object();

		public int id;
		public InputStream in;
		public PrintStream out;
		public Object source;

		public static FileDiscriptor shared(int id, PrintStream out) {
			return new FileDiscriptor(id, out, SHARED);
		}

		public static FileDiscriptor shared(int id, InputStream in) {
			return new FileDiscriptor(id, in, SHARED);
		}

		public FileDiscriptor(int id, InputStream in) {
			this.id = id;
			this.in = in;
		}
		public FileDiscriptor(int id, InputStream in,Object source) {
			this(id, in);
			this.source = source;
		}
		public FileDiscriptor(int id, PrintStream out) {
			this.id = id;
			this.out = out;			
		}
		public FileDiscriptor(int id, PrintStream out,Object source) {
			this(id, out);
			this.source = source;
		}
		public InputStream getIn() {
			return in;
		}
		public void setIn(InputStream in) {
			this.in = in;
		}
		public PrintStream getOut() {
			return out;
		}
		public void setOut(PrintStream out) {
			this.out = out;
		}
		public Object getSource() {
			return source;
		}
		public void setSource(Object source) {
			this.source = source;
		}
		public int getId() {
			return id;
		}


	}

	private volatile Map<Integer,FileDiscriptor> files;

	public static class SuspendException extends FshException {

		public IJob job;



		public SuspendException(IJob job) {
			this.job = job;
		}

		private static final long serialVersionUID = 1L;

	}


	public static class ConsoleSignalHandler {
		ShellContext ctx;
		String action;
		public ConsoleSignalHandler(ShellContext ctx,String action) {
			this.ctx = ctx;
			this.action = action;
		}

	}

	public enum Option {
		Unsupported("")
		, Option("o")
		, MarkAllForExport("a", "allexport")
		, ReprtJobStausImediately("b", "notify")
		, ExitImediately("e", "errexit")
		, DisableFilenameExpansion("f", "noglob")
		, RistrictectShell ("r")
		, ExitAfterOne ("t", "onecmd")
		, NullParameterIsError ("u", "nounset")
		, PrintLinesAsRead ("v", "verbose")
		, PrintCommandTrace ("x", "xtrace")
		, DoBraceExpantion ("B", "braceexpand")
		, NoClobberRedirect ("C", "noclobber")
		, DontFollowLinks ("P", "physical")
		// set -o pipefail: a pipeline's status is the last failed stage's
		, PipeFail ("\u0000pipefail", "pipefail")
		// set -E: functions, ( ) and pipe stages inherit the ERR trap
		, ErrTrace ("E", "errtrace")
		// set -n: read commands without running them (a script's syntax check)
		, NoExec ("n", "noexec")
		// set -T: functions inherit the DEBUG and RETURN traps
		, FuncTrace ("T", "functrace")
		// set -H: history expansion of typed lines (!!, !$, ^old^new); on in an interactive shell
		, HistExpand ("H", "histexpand")
		// set -o history: commands go into the history (typed ones, or a script's); on in an interactive shell
		, History ("\u0000history", "history")
		// bash's, kept so set -o and $- show them: -h -k -m -p and the names
		, Hashall ("h", "hashall")
		, Keyword ("k", "keyword")
		, Monitor ("m", "monitor")
		, Privileged ("p", "privileged")
		, Posix ("\u0000posix", "posix")
		, Emacs ("\u0000emacs", "emacs")
		, Vi ("\u0000vi", "vi")
		, IgnoreEof ("\u0000ignoreeof", "ignoreeof")
		, InteractiveComments ("\u0000interactive-comments", "interactive-comments")
		, NoLog ("\u0000nolog", "nolog")
		, KeyboardEcho ("kbecho")
		, VerboseError ("verboseError")
		;
		public final String label;
		/** the name for set -o (errexit for -e) */
		public final String longName;


		private Option(String label) {
			this(label, label);
		}

		private Option(String label, String longName) {
			this.label = label;
			this.longName = longName;
		}

		public static Option find(String name) {
			for(Option o : values()) {
				if( o.label.equals(name) || (!name.isEmpty() && o.longName.equals(name))) {
					return o;
				}
			}
			return Unsupported;
		}
	}

	public enum ConsoleState {ReadLine,Executing}

	/**
	 * Define only signals specified by https://www.gnu.org/software/bash/manual/bash.html#index-trap 
	 */
	public enum ConsoleMetaSignal {
		UnKnown(-1,"")
		, Exit(0,"EXIT")
		, Err(3,"ERR")
		, Debug(1,"DEBUG")
		, Return(2,"RETURN")

		;

		public final String label;
		public final int value;

		private ConsoleMetaSignal(int value,String label) {
			this.label = label;
			this.value = value;
		}

		public static ConsoleMetaSignal find(String name) {
			for(ConsoleMetaSignal o : values()) {
				if( o.label.equals(name)) {
					return o;
				}
			}
			return UnKnown;
		}
	}

	public enum Prompt{
		Primary("PS1"),Secondary("PS2"),Select("PS3"),BeforeExecute("PS0"),EchoCommand("PS4");

		public final String name;
		private Prompt(String name) {
			this.name= name;			
		}

	}

	private static String defaultPath ;//= "/usr/bin:/bin:/usr/sbin:/sbin";
	public static final String PATH = "PATH";
	public static final String VARIABLE_OLDPWD = "OLDPWD";
	public static final String VARIABLE_PWD = "PWD";
	public static final String VARIABLE_TERMINAL_WIDTH = "TERMINAL_WIDTH";
	public static final String IFS = "IFS";

	public static final String VARIABLE_PS0 = "PS0";
	public static final String VARIABLE_PS1 = "PS1";
	public static final String VARIABLE_PS2 = "PS2";
	public static final String VARIABLE_PS3 = "PS3";
	public static final String VARIABLE_PS4 = "PS4";


	public static final String VARIABLE_HISTSIZE = "HISTSIZE";
	public static final String VARIABLE_HISTFILE = "HISTFILE";
	public static final String VARIABLE_HISTTIMEFORMAT = "HISTTIMEFORMAT";
	private static final String VARIABLE_HISTCHARS = "histchars";

	/** HISTSIZE or HISTFILE came from the environment (a shell that is not interactive keeps them) */
	private boolean historyFromEnvironment;
	/** fsh's version: the pom's, as the build wrote it to version.properties */
	public static final String VERSION = loadVersion();

	private static String loadVersion() {
		try (java.io.InputStream in = Console.class.getResourceAsStream("version.properties")) {
			if( in != null ) {
				java.util.Properties p = new java.util.Properties();
				p.load(in);
				return p.getProperty("version", "unknown");
			}
		} catch (IOException e) {
			// unknown
		}
		return "unknown";
	}
	/*
[n]<<[-]word
        here-document
delimiter
	 */
	public static boolean debugPositional = false;
	//terminal used for debugging
	public static PrintStream System_out = System.out;

	/** writes to the shell's own standard output: on a broken pipe the shell ends with 141 (bash dies of SIGPIPE) */
	static final class BrokenPipeGuard extends java.io.FilterOutputStream {
		BrokenPipeGuard(java.io.OutputStream out) {
			super(out);
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			try {
				out.write(b, off, len);
			} catch (IOException e) {
				throw broken(e);
			}
		}

		@Override
		public void write(int b) throws IOException {
			try {
				out.write(b);
			} catch (IOException e) {
				throw broken(e);
			}
		}

		@Override
		public void flush() throws IOException {
			try {
				out.flush();
			} catch (IOException e) {
				throw broken(e);
			}
		}

		private static IOException broken(IOException e) {
			String m = String.valueOf(e.getMessage());
			if( m.contains("Broken pipe") || m.contains("EPIPE")) {
				Runtime.getRuntime().halt(141);
			}
			return e;
		}
	}
	public static PrintStream System_err = System.err;
	public static InputStream System_in = System.in;
	private InputStream stdIn = System.in;
	private PrintStream stdOut = System.out;
	private PrintStream stdErr = System.err;
	public List<HistoryEntry> history = new ArrayList<>();
	/** $? of the shell (the main thread); a stage (pipe stage, job, <(cmd)) has its own */
	private int lastExitCode;

	/**
	 * $? where this runs: the stage's own in a stage (a <(cmd) or a job runs at the same time as
	 * the shell, and its last command must not change the shell's $?), else the shell's.
	 */
	private int status() {
		StageState s = stage.get();
		return s != null ? s.lastExitCode : lastExitCode;
	}

	private void status(int code) {
		StageState s = stage.get();
		if( s != null ) {
			s.lastExitCode = code;
		} else {
			lastExitCode = code;
		}
	}
	private String adminMessage;
	// read and written by the console thread, background jobs, signal handlers and the IDE
	private Map<String,List<PropertyChangeListener>> listners = new ConcurrentHashMap<>();

	public static Map<String,Constructor<? extends ShellCommand>> commands;


	boolean eof = false;
	Map<String,Object> alias = new ConcurrentSkipListMap<>();

	private VirtualFileSourceFactory tree;
	public boolean forceHeadless=true;
	public boolean isInteractive=false;
	/** the shell reads typed lines in a window of a program: the history is kept by the line reader, not per command run */
	public boolean windowShell;
	/** said once per shell: a line with a plain password was kept out of the history */
	private boolean warnedPlainSecret;	
	private Map<String,ShellFunction> functions = new ConcurrentSkipListMap<>();

	// (a hash map: it is looked up several times for each command; listings sort it themselves)
	Map<String,Object> variables = new ConcurrentHashMap<>();
	List<Object> positionalParameters = new ArrayList<>();
	public List<Option> options = new OptionList();

	/**
	 * The set -o options on: a list, as before, that knows at once whether one is on (an EnumSet,
	 * replaced when one is set: isOptionEnabled is asked for each command, set seldom).
	 */
	static final class OptionList extends java.util.AbstractList<Option> {
		private volatile java.util.EnumSet<Option> on = java.util.EnumSet.noneOf(Option.class);
		private volatile Option [] array = new Option[0];

		OptionList() {
		}

		OptionList(java.util.Collection<Option> from) {
			addAll(from);
		}

		private void set(java.util.EnumSet<Option> n) {
			array = n.toArray(new Option[0]);
			on = n;
		}

		@Override
		public boolean contains(Object o) {
			return o instanceof Option && on.contains(((Option) o));
		}

		@Override
		public Option get(int index) {
			return array[index];
		}

		@Override
		public int size() {
			return array.length;
		}

		@Override
		public java.util.Iterator<Option> iterator() {
			return java.util.Arrays.asList(array).iterator();
		}

		@Override
		public synchronized boolean add(Option o) {
			if( on.contains(o)) {
				return false;
			}
			java.util.EnumSet<Option> n = java.util.EnumSet.copyOf(on);
			n.add(o);
			set(n);
			return true;
		}

		@Override
		public synchronized boolean addAll(java.util.Collection<? extends Option> c) {
			java.util.EnumSet<Option> n = java.util.EnumSet.copyOf(on);
			boolean ret = n.addAll(c);
			set(n);
			return ret;
		}

		@Override
		public synchronized boolean remove(Object o) {
			if( !contains(o)) {
				return false;
			}
			java.util.EnumSet<Option> n = java.util.EnumSet.copyOf(on);
			n.remove(o);
			set(n);
			return true;
		}

		@Override
		public synchronized void clear() {
			set(java.util.EnumSet.noneOf(Option.class));
		}
	}
	// (names differ by case: A and a are two variables. On Windows, whose environment ignores case, a
	// name written in capitals, as scripts write PATH, is also the environment's variable of any case, Path
	// here; any other spelling (path) is its own: see envKey)
	private final Map<String,Object> environmentVariables = new ConcurrentSkipListMap<>();
	private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().startsWith("windows");

	/**
	 * The key that the environment variable name is stored under: name itself, or on Windows, when name
	 * is in capitals and the environment has it with other case (PATH for Path), that key.
	 */
	private String envKey(String name) {
		if( !WINDOWS || name == null || environmentVariables.containsKey(name) || !name.equals(name.toUpperCase(java.util.Locale.ROOT))) {
			return name;
		}
		for(String key : environmentVariables.keySet()) {
			if( key.equalsIgnoreCase(name)) {
				return key;
			}
		}
		return name;
	}

	/** name as the shell knows the variable: on Windows PATH is Path when the environment has it so (see envKey) */
	public String canonicalName(String name) {
		return envKey(name);
	}

	private Object envGet(String name) {
		return environmentVariables.get(envKey(name));
	}

	private boolean envHas(String name) {
		return environmentVariables.containsKey(envKey(name));
	}

	private Object envPut(String name, Object value) {
		return environmentVariables.put(envKey(name), value);
	}

	private Object envRemove(String name) {
		return environmentVariables.remove(envKey(name));
	}
	DebugContext debugContext = new DebugContext();
	private int lastPid = 0;

	/** $! */
	public void setLastPid(int pid) {
		lastPid = pid;
	}
	public JobManager jobManager = new JobManager();


	/**
	 * The system property that keeps fsh from taking the process's OS signals (TERM, INT, HUP ...
	 * for trap): "false" where fsh runs inside another program, such as an SSH server whose
	 * sessions are fsh, so that program still stops on SIGTERM. Read once, as this class loads.
	 */
	public static final String PROP_OS_SIGNALS = "parley.fsh.osSignals";

	static {
		commands = new TreeMap<>();
		
		registerCommand(new Alias());
		registerCommand(new Logout());
		registerCommand(new Fc());

		registerCommand(new Bg());
		registerCommand(new Bind());

		registerCommand(new Clear());
		
		registerCommand(new Cd());
		registerCommand(new Cp());
		registerCommand(new Connect());
		registerCommand(new Cred());
		
		registerCommand(new Dirs());
		registerCommand(new Disown());
		
		registerCommand(new Eval());
		registerCommand(new Exit());
		registerCommand(new Exec());
		registerCommand(new Echo());
		registerCommand(new Export());
		registerCommand(new Expr());

		registerCommand(new Fg());
		registerCommand(new Find());
		
		registerCommand(new Help());
	
		registerCommand(new History());

		registerCommand(new Jobs());
		registerCommand(new Kill());

		registerCommand(new Let());
		registerCommand(new Ln());
		registerCommand(new Ls());

		registerCommand(new Mkdir());
		registerCommand(new Mv());
		
		registerCommand(new Popd());
		registerCommand(new Pushd());
		registerCommand(new Pwd());


		registerCommand(new Return());
		registerCommand(new Rm());
		registerCommand(new Read());

		
		registerCommand(new Set());
		registerCommand(new Shift());
		registerCommand(new Sleep());
		registerCommand(new Source());


		registerCommand(new Touch());
		registerCommand(new Trap());

		registerCommand(new Unalias());
		registerCommand(new True());
		registerCommand(new False());
		registerCommand(new Colon());
		registerCommand(new Test());
		registerCommand(new Readonly());
		registerCommand(new Printf());
		registerCommand(new Getopts());
		registerCommand(new Mapfile());
		registerCommand(new Readarray());
		registerCommand(new Shopt());
		registerCommand(new Type());
		registerCommand(new Hash());
		registerCommand(new Dot());
		registerCommand(new Builtin());
		registerCommand(new CommandCmd());
		registerCommand(new Caller());
		registerCommand(new BracketTest());
		registerCommand(new Disconnect());
		registerCommand(new Unset());

		registerCommand(new Wait());
		registerCommand(new Compgen());
		registerCommand(new Complete());
		registerCommand(new Times());
		registerCommand(new Suspend());
		registerCommand(new Compopt());
		registerCommand(new Enable());
		registerCommand(new Umask());
		registerCommand(new Ulimit());
		registerCommand(new Wc());
		registerCommand(new PluginsCommand());
		registerCommand(new Browse());
		// (the terminal browser's commands, built in with it: parley-files-viewer-tui)
		registerCommand(new View());
		registerCommand(new Edit());
		registerCommand(new Search());

		// fsh's own versions of the system's programs: builtins where the system has none, or when
		// turned on (enable name, shopt -s fshutils); see UTILITIES
		registerUtility(new Cat());
		registerUtility(new Grep());
		registerUtility(new Sed());
		registerUtility(new Tee());
		registerUtility(new Tr());
		registerUtility(new Cut());
		registerUtility(new Uniq());
		registerUtility(new Sort());
		registerUtility(new Tail());
		registerUtility(new Head());
		registerUtility(new Rev());
		registerUtility(new Nl());
		registerUtility(new Paste());
		registerUtility(new Fold());
		registerUtility(new Comm());
		registerUtility(new Join());
		registerUtility(new Cmp());
		registerUtility(new Diff());
		registerUtility(new Basename());
		registerUtility(new Dirname());
		registerUtility(new Realpath());
		registerUtility(new Readlink());
		registerUtility(new Stat());
		registerUtility(new Du());
		registerUtility(new Df());
		registerUtility(new FileType());
		registerUtility(new Split());
		registerUtility(new Truncate());
		registerUtility(new Which());
		registerUtility(new Chmod());
		registerUtility(new Chown());
		registerUtility(new Chgrp());
		registerUtility(new Env());
		registerUtility(new Printenv());
		registerUtility(new us.bringardner.fsh.commands.Date());
		registerUtility(new Seq());
		registerUtility(new Yes());
		registerUtility(new Whoami());
		registerUtility(new Hostname());
		registerUtility(new TrustHost());
		registerUtility(new Uname());
		registerUtility(new Base64());
		registerUtility(new Xxd());
		registerUtility(new Hexdump());
		registerUtility(new Od());
		registerUtility(new Gzip());
		registerUtility(new Zip());
		registerUtility(new Unzip());
		registerUtility(new Tar());
		registerUtility(new Curl());
		registerUtility(new Xargs());
		registerUtility(new Gunzip());
		registerUtility(new Zcat());
		registerUtility(new Md5sum());
		registerUtility(new Sha1sum());
		registerUtility(new Sha256sum());
		registerUtility(new Sha512sum());
		registerUtility(new Tac());
		registerUtility(new Wget());
		
		// (not where fsh runs inside another program, whose signals are that program's)
		if( !"false".equals(System.getProperty(PROP_OS_SIGNALS)) ) {
			registerSignals();
		}
	}

	/** the commands plugins added: name -> the jar it came from */
	public static final Map<String, String> pluginCommands = new java.util.concurrent.ConcurrentSkipListMap<>();
	/** what went wrong adding plugins' commands, and the commands not added (a builtin has the name) */
	public static final List<String> pluginNotes = new java.util.concurrent.CopyOnWriteArrayList<>();

	/**
	 * Load fsh's plugins (parley-core's Plugins: the jars in fsh's plugin folders) and add the
	 * commands they provide (us.bringardner.fsh.spi.CommandProvider). A builtin, or a command an
	 * earlier plugin added, keeps its name. Once per JVM; restricted leaves out the user's folders.
	 */
	public static synchronized void loadPlugins(boolean restricted) {
		if( us.bringardner.parley.plugin.Plugins.report() != null ) {
			return;
		}
		us.bringardner.parley.plugin.Plugins.load("fsh", restricted);
		addPluginCommands();
	}

	/**
	 * The providers of type from the application and its plugins, each class once: a plugin built
	 * into fsh (the installers carry theirs on fsh's class path) that is in a plugin folder too is
	 * found twice, as the same class.
	 */
	public static <S> List<S> pluginProviders(Class<S> type, java.util.function.Consumer<Throwable> onError) {
		List<S> ret = new ArrayList<>();
		java.util.Set<String> seen = new java.util.HashSet<>();
		for(S p : us.bringardner.parley.plugin.Plugins.providers(type, onError)) {
			if( seen.add(p.getClass().getName())) {
				ret.add(p);
			}
		}
		return ret;
	}

	/** add the commands the loaded plugins provide (see loadPlugins) */
	public static synchronized void addPluginCommands() {
		for(us.bringardner.fsh.spi.CommandProvider p : pluginProviders(
				us.bringardner.fsh.spi.CommandProvider.class, e -> pluginNotes.add("a command provider cannot be loaded: "+e))) {
			String from = pluginSource(p.getClass());
			List<ShellCommand> added;
			try {
				added = p.commands();
			} catch (RuntimeException | LinkageError e) {
				pluginNotes.add(from+": its commands cannot be made: "+e);
				continue;
			}
			for(ShellCommand cmd : added) {
				String name = cmd.getName();
				if( commands.containsKey(name)) {
					String other = pluginCommands.get(name);
					pluginNotes.add(name+" from "+from+": not added, "+(other == null ? "a builtin" : other+"'s "+name)+" has the name");
					continue;
				}
				try {
					commands.put(name, cmd.getClass().getConstructor());
					pluginCommands.put(name, from);
				} catch (NoSuchMethodException e) {
					pluginNotes.add(name+" from "+from+": not added, it has no public constructor without arguments");
				}
			}
		}
	}

	/** the jar (file name) a plugin's class came from, or its class name */
	public static String pluginSource(Class<?> cls) {
		try {
			java.security.CodeSource cs = cls.getProtectionDomain().getCodeSource();
			if( cs != null && cs.getLocation() != null ) {
				return new java.io.File(cs.getLocation().toURI()).getName();
			}
		} catch (java.net.URISyntaxException | RuntimeException e) {
			// (as below)
		}
		return cls.getName();
	}



	

	/**
	 * Handle all OS signals to prevent default behavior
	 */
	private static void registerSignals() {
		Map<Integer, String> signals = Trap.getLocalSignals();
		// the signals the launcher saw ignored before the JVM took some for itself (fshexec -j)
		java.util.Set<Integer> launcherIgnored = new java.util.HashSet<>();
		for(String n : System.getProperty("parley.fsh.ignoredAtStart", "").split(",")) {
			if( n.matches("[0-9]{1,3}")) {
				launcherIgnored.add(Integer.parseInt(n));
			}
		}
		for(Integer  i : signals.keySet()) {
			String name = signals.get(i);
			Sig signal = Sig.of(name);
			try {
				OsSignals.Handler handler = (s)->{
					Console c = shell;
					if( c != null ) {
						c.osSignal(s.getNumber(), name);
					}
				};
				if( launcherIgnored.contains(signal.getNumber()) && !name.equals("PIPE") && !name.equals("CHLD")) {
					// (ignored when the shell started, though the JVM may handle it now)
					SignalState.IGNORED_AT_START.add(signal.getNumber());
				}
				OsSignals.Disposition old = OsSignals.install(signal, handler);
				if( (old.isIgnored() || launcherIgnored.contains(signal.getNumber())) && !name.equals("PIPE") && !name.equals("CHLD")) {
					// ignored when the shell started: it stays so, and cannot be trapped (bash's)
					OsSignals.ignore(signal);
					SignalState.IGNORED_AT_START.add(signal.getNumber());
				}
				SignalState.HANDLERS.put(signal.getNumber(), handler);
			} catch (Exception e) {
				if( !e.getLocalizedMessage().startsWith("Signal already used ")) {
					System_err.println(e.getLocalizedMessage());
				}
			}
		}
	}

	/**
	 * The shell program (not one inside another program) starts as bash does: in the directory
	 * it was started in, with HOME from the environment.
	 */
	private void startAsBash() {
		try {
			String home = System.getenv("HOME");
			if( home != null && !home.isEmpty()) {
				envPut("HOME", home);
				homeDir = tree.createFileSource(home);
			}
			FileSource start = tree.createFileSource(System.getProperty("user.dir"));
			if( !startedInInstallDir() && start.isDirectory()) {
				setCurrentDirectory(start);
			}
		} catch (IOException e) {
			// it stays in HOME
		}
	}

	/**
	 * True when this is an installed (jpackage) fsh started in its own folder, as the Start menu
	 * shortcut does: that is not a directory anyone chose, so fsh starts in HOME instead.
	 */
	private static boolean startedInInstallDir() {
		String app = System.getProperty("jpackage.app-path");
		if( app == null || app.isEmpty()) {
			return false;
		}
		java.nio.file.Path dir = java.nio.file.Path.of(app).toAbsolutePath().getParent();
		return dir != null && dir.equals(java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath());
	}

	/** the shell this program is (Console.main): signals for the process are its own; null when fsh runs inside another program */
	private static volatile Console shell;
	/** when SIGINT last came while a program had the terminal (System.nanoTime) */
	private static volatile long lastInterrupt;

	/**
	 * Ctrl-C was typed for a program that had the terminal since nanos (System.nanoTime). The
	 * program may end of it before the shell hears of it, so this waits a little for that.
	 */
	public static boolean interruptTypedSince(long nanos) {
		long until = System.currentTimeMillis()+250;
		while( true ) {
			long last = lastInterrupt;
			if( last != 0 && last-nanos >= 0 ) {
				return true;
			}
			if( System.currentTimeMillis() >= until ) {
				return false;
			}
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				return false;
			}
		}
	}

	/** signals with a trap, run when the command that is running is done (as bash runs them) */
	private final java.util.Queue<Integer> pendingSignals = new java.util.concurrent.ConcurrentLinkedQueue<>();

	public boolean hasPendingSignal() {
		return !pendingSignals.isEmpty();
	}

	/** a trap is set for the signal */
	public boolean hasTrap(int signum) {
		List<ConsoleSignalHandler> h = osSignalHandlers.get(signum);
		return h != null && !h.isEmpty();
	}

	/** the next signal that came (its trap not run yet), or -1 */
	public int nextPendingSignal() {
		Integer s = pendingSignals.poll();
		return s == null ? -1 : s;
	}

	/** the signal came: its trap runs when the shell is between commands */
	public void queueSignal(int signum) {
		pendingSignals.add(signum);
	}

	/** run the traps of the signals that came */
	public void runPendingTraps(ShellContext ctx) {
		Integer signum;
		while( (signum = pendingSignals.poll()) != null ) {
			runOsTrap(signum, ctx);
		}
	}

	/**
	 * A signal for this process. Interactive: Ctrl-C and Ctrl-Z are keys the shell reads, except
	 * while a program has the terminal; then they signal the program, and Ctrl-Z stops its job.
	 * Other signals for an interactive shell are ignored, as bash ignores INT, QUIT, TERM and TSTP,
	 * but SIGHUP ends it. A script runs its trap for the signal, or ends (128 + the signal).
	 */
	private void osSignal(int signum, String name) {
		if( name.equals("CHLD") || name.equals("WINCH") || name.equals("CONT") || name.equals("URG") || name.equals("INFO")) {
			return;
		}
		if( name.equals("PIPE") && !osSignalHandlers.containsKey(signum)) {
			// a write to a pipe no one reads fails instead (an internal pipe's writer goes on); the
			// shell's own standard output on a broken pipe ends it with 141, as SIGPIPE ends bash
			// (see BrokenPipeGuard). (A handler, not SIG_IGN, so programs get SIGPIPE as usual.)
			return;
		}
		if( isInteractive && !name.equals("HUP")) {
			if( name.equals("INT")) {
				// (the program it ended may have given the terminal back already)
				lastInterrupt = System.nanoTime();
			} else if( NativeKeyboard.isTerminalLent()) {
				IJob job = foregroundJobs.peekLast();
				if( name.equals("TSTP") && job != null ) {
					// the program stopped (the terminal echoed ^Z): so does its job
					System_out.println();
					System_out.flush();
					Thread t = new Thread(() -> job.stopJob("TSTP"), "Ctrl-Z");
					t.setDaemon(true);
					t.start();
				}
			}
			return;
		}
		if( osSignalHandlers.containsKey(signum)) {
			pendingSignals.add(signum);
			return;
		}
		if( name.equals("TSTP") || name.equals("TTIN") || name.equals("TTOU")) {
			return;
		}
		if( isInteractive ) {
			// SIGHUP: as bash, the jobs get it too
			for(IJob job : jobManager.getJobs()) {
				if( !job.isIgnoreSignal(ConsoleSignal.Hup)) {
					job.signalJob(signum);
				}
			}
		}
		handleMetaSignal(ConsoleMetaSignal.Exit);
		System_out.flush();
		System_err.flush();
		disconnectAll(EXIT_DISCONNECT_MILLIS);
		System.exit(128+signum);
	}

	public static synchronized void setNextPid(int pid) {
		JobManager.setNextPid(pid);
	}



	public static class HistoryEntry {
		public long time;
		public boolean  saved;
		public String command;

		public HistoryEntry(long time, boolean saved,String command) {
			this.time = time;
			this.saved = saved;
			this.command = command;
		}

		public HistoryEntry(String command) {
			this.command = command;
			time = System.currentTimeMillis();
		}



	}

	private static int cmdCnt=0;
	private static synchronized int getCmdCnt() {
		return cmdCnt++;
	}

	/** export name of a variable with no value: exported when it gets one */
	public final java.util.Set<String> pendingExports = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/** the variables commands running now were given (var=1 cmd), with what they will get back */
	public final java.util.Deque<List<Object[]>> temporaryAssignments = new java.util.concurrent.ConcurrentLinkedDeque<>();

	/** this thread runs a pipe stage or a background job (not the shell's own commands) */
	public static final ThreadLocal<Boolean> IN_COMMAND_THREAD = ThreadLocal.withInitial(() -> false);

	public static class CommandThread extends SignalEnabledThread {
		public int exitCode=-1212;
		public long start;
		public long end;
		public Exception error;
		/** what runs */
		public ShellTask task;
		public ShellContext ctx;

		public CommandThread(ShellContext ctx, ShellTask task) {
			this.ctx = ctx;
			this.task = task;
			setName("Command "+getCmdCnt());
		}
		
		public Thread getThread() {
			return thread;
		}

		public void pause(boolean b) {
			ctx.setPause(b);
		}

		public boolean isPaused() {
			return ctx.isPaused();
		}

		public JobState getState() {
			JobState ret = isPaused()?JobState.Suspended:isRunning()?JobState.Running:JobState.Termnated;

			return ret;
		}

		public String toString() {
			return task.text();
		}

		@Override
		public void run() {
			started = running = true;
			start = System.currentTimeMillis();
			IN_COMMAND_THREAD.set(true);
			try {
				if( ctx.isIsolated()) {
					// a pipe stage: its own directory, options and traps
					ctx.console.enterStage();
					ctx.stageTraps = ctx.console.currentOsTraps();
				}
				exitCode = task.run(ctx);
				ctx.subshellDone();
			} catch (Exception e) {
				error = e;
				// a stage or job that exits (exit 3, set -e) has that status; another error is 1
				// (return in a pipe stage ends that stage with its status, as in bash)
				exitCode = e instanceof ExitException ? ((ExitException) e).exitCode
						: e instanceof us.bringardner.fsh.signal.ReturnException ? ((us.bringardner.fsh.signal.ReturnException) e).exitCode
						: e instanceof us.bringardner.fsh.signal.SignalException ? ((us.bringardner.fsh.signal.SignalException) e).exitCode() : 1;
			}
			if( terminatedBy != null ) {
				// ended by kill: 128 + the signal, as in bash (143 for TERM)
				exitCode = 128+terminatedBy;
			} else if( ctx.isIsolated()) {
				exitCode = ctx.console.endStage(ctx, exitCode);
			}
			ctx.stdout.flush();
			close(ctx.console,ctx.stdout);
			ctx.endSubshell(exitCode);
			end = System.currentTimeMillis();
			running = false;
		}

		@Override
		public void stop() {
			
			ctx.setExecption(new ExitException(ctx, 1));
			ctx.setPause(true);
			super.stop();
		}

		/** the signal that ended this (kill), or null */
		private volatile Integer terminatedBy;

		@Override
		public void handleSignal(ConsoleSignal signal)  {
			//throw new RuntimeException("CommandThread Not implemented");
			switch (signal) {
			case Hup:
			case Interupt:
			case Terminate:
			case Kill:
				terminatedBy = signal.value;
				break;
			default:
				break;
			}
			List<CommandThread> kids = task.children();
			if( !kids.isEmpty()) {
				for(CommandThread kid : kids) {
					kid.handleSignal(signal);
				}
			} else if( signal == ConsoleSignal.Hup || signal == ConsoleSignal.Interupt || signal == ConsoleSignal.Terminate || signal == ConsoleSignal.Kill ) {
				ctx.setExecption(new LoopControlException(LoopControl.Break,-1));
			} else if( signal == ConsoleSignal.Suspend ) {
				ctx.setExecption(new SuspendException(null));
			}
		}
	}



	/** false when the shell runs inside another program (such as a test): exit then ends the console, not the JVM */
	public static volatile boolean exitJvm = true;

	public static void exit(Console console,int exitCode) {
		console.runLogout();
		if( console.isRunning()) {
			console.stop();
		}
		// (after the jobs and the logout, which may still be using them)
		console.disconnectAll(EXIT_DISCONNECT_MILLIS);
		KeyboardReader kb = console.getKeyboadReader(false);
		if (kb instanceof ConsoleFrame) {
			ConsoleFrame cf = (ConsoleFrame) kb;
			cf.dispose();
		}
		if( !console.isInteractive && exitJvm ) {
			StackTraceElement[] trace = Thread.currentThread().getStackTrace();
			for(StackTraceElement t  : trace) {
				if( t.getClassName().startsWith("org.junit")) {
					//  junit will stop testing prematurely if we call System.exit :-(
					return;
				}
			}

			System.exit(exitCode);
		}
	}

	/**
	 * The shell will not open a window (ConsoleFrame): it runs a script or -c's command, or its
	 * input is a terminal, a pipe or a file. (Only an interactive shell started with none of them,
	 * as from an IDE, has one.)
	 */
	static boolean noWindow(String [] args) {
		for (int i = 0; i < args.length; i++) {
			String a = args[i];
			if( a.equals("--")) {
				return i+1 < args.length;
			}
			if( a.startsWith("--")) {
				if( a.equals("--rcfile") || a.equals("--init-file")) {
					i++;
				}
				continue;
			}
			if( a.startsWith("-") || a.startsWith("+")) {
				if( a.length() > 1 && a.substring(1).chars().allMatch(Character::isLetter) && a.indexOf('c') > 0 && a.startsWith("-")) {
					return true;
				}
				if( a.matches("[-+][a-zA-Z]*[oO]")) {
					// (-o name: its name)
					i++;
				}
				continue;
			}
			// a script
			return true;
		}
		return NativeKeyboard.isAvailible() && (NativeKeyboard.inputIsTerminal() || NativeKeyboard.inputIsPipeOrFile());
	}

	public static void main(String args[]) throws IOException {
		// (what the shell was given, before the runtime and the shell open their own)
		NativeKeyboard.noteOpenAtStart();
		// the plugins, before anything looks up the file systems (fsh -r: not the user's)
		boolean restricted = false;
		try {
			restricted = Invocation.parse(args).restricted;
		} catch (Invocation.Bad e) {
			// (execute reports it)
		}
		loadPlugins(restricted);
		// temporary files (here-documents, fifos) in $TMPDIR, as bash's
		String tmpdir = System.getenv("TMPDIR");
		if( tmpdir != null && !tmpdir.isEmpty() && new java.io.File(tmpdir).isDirectory()) {
			System.setProperty("java.io.tmpdir", tmpdir);
		}
		if( NativeKeyboard.NATIVE_IMAGE && System.getProperty("parley.fsh.argv0") == null ) {
			// (as a launcher gives it to the JVM: how the shell was called, such as sh; without the
			// library, the program's own path)
			String a0 = null;
			try {
				a0 = NativeKeyboard.isAvailible() ? NativeKeyboard.argv() : null;
			} catch (UnsatisfiedLinkError e) {
			}
			if( a0 == null ) {
				a0 = ProcessHandle.current().info().command().orElse(null);
			}
			if( a0 != null ) {
				System.setProperty("parley.fsh.argv0", a0);
			}
		}
		if( System.getProperty("java.awt.headless") == null && (NativeKeyboard.NATIVE_IMAGE || noWindow(args))) {
			// (a native image has no AWT, so never a window)
			// (asking whether there is a display loads AWT, which takes longer than the rest of the
			// start: with a script, -c or a terminal there is never a window, so it is not asked)
			System.setProperty("java.awt.headless", "true");
		}
		// the shell's standard output: a broken pipe ends the shell, as SIGPIPE ends bash
		// (LfPrintStream: println ends a line with LF on every platform, as echo and printf do)
		System_out = LfPrintStream.of(new PrintStream(new java.io.BufferedOutputStream(new BrokenPipeGuard(new java.io.FileOutputStream(java.io.FileDescriptor.out)), 8192), true, us.bringardner.fsh.RawUtf8.CHARSET));
		System.setOut(System_out);
		// (its standard error too writes the bytes that are not UTF-8 as they were: RawUtf8)
		System_err = LfPrintStream.of(new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err), true, RawUtf8.CHARSET));
		System.setErr(System_err);

			Console c = new Console();
			shell = c;
			c.startAsBash();
			Runtime.getRuntime().addShutdownHook(new Thread(){
				@Override
				public void run(){
					c.saveHistory();
				}
			});

			// Dont't forget: TERM & QUIT both exit but QUIT dumps core and Java won't let us handle QUIT
			if( NativeKeyboard.inputIsPipeOrFile()
					|| (GraphicsEnvironment.isHeadless() && NativeKeyboard.isAvailible() && !NativeKeyboard.inputIsTerminal())) {
				// a pipe, a file or /dev/null: read as bash reads it, and shared with the programs it
				// runs (only a terminal is a keyboard; without one, the window is, unless headless)
				System_in = new ProcessStdin();
			}
			c.setStdIn(System_in);
			// (fsh script 3<file: the script has 3, as bash's would)
			c.importInheritedDescriptors();

			// called as sh (or with POSIXLY_CORRECT in the environment): posix mode, as bash's
			String argv0 = System.getProperty("parley.fsh.argv0", "");
			String base = argv0.substring(argv0.lastIndexOf('/')+1);
			if( base.equals("sh") || base.equals("-sh") || System.getenv("POSIXLY_CORRECT") != null ) {
				c.setOption(Option.Posix, true);
			}

			int ret = c.execute(args);

			if( c.readsTypedCommands()) {
				c.setName("Console");
				c.setDaemon(false);
				c.start();
				while(c.isAlive()) {
					try {
						c.join(0);
					} catch (InterruptedException e) {
					}
				}
				c.runLogout();
				c.disconnectAll(EXIT_DISCONNECT_MILLIS);
				System.exit(c.getLastExitCode());
			} else {
				Console.exit(c,ret);
			}
		

	}

	/** the outputs more than one holds (a job started with a pipe stage's), and how many do */
	private static final Map<OutputStream, int[]> sharers = new java.util.IdentityHashMap<>();

	/**
	 * out is held by one more (a job started with it, cmd &amp; in a pipe stage): as a file
	 * descriptor, it is closed when the last one that holds it closes it.
	 */
	public static void share(Console console, OutputStream out) {
		if( out == null || out == console.stdOut || out == System_out || out == System_err ) {
			return;
		}
		synchronized (sharers) {
			int[] count = sharers.get(out);
			if( count == null ) {
				sharers.put(out, new int[] {2});
			} else {
				count[0]++;
			}
		}
	}

	public static void close(Console console,OutputStream out) {
		if( console.stdOut == out ) {
			return;
		}
		synchronized (sharers) {
			int[] count = sharers.get(out);
			if( count != null ) {
				// (another still holds it: the last one closes it)
				if( --count[0] <= 1 ) {
					sharers.remove(out);
				}
				return;
			}
		}
		if( out != System_out && out != System_err) {
			try {
				out.close();
			} catch (IOException e) {
			}
		}		
	}

	/** in is the process's standard input, and it is a terminal (the keyboard) */
	public static boolean isKeyboard(InputStream in) {
		return in == System_in && !(in instanceof ProcessStdin);
	}

	public static void close(Console console,InputStream in) {
		if( console.stdIn == in ) {
			return;
		}
		if( in != System_in) {
			try {
				in.close();
			} catch (IOException e) {
			}
		}		
	}


	/**
	 * Only used for testing...
	 * @param args
	 */
	public Console(String ... args) {
		this();
		if( args !=null) {
			for (String a : args) {
				positionalParameters.add(a);
			}

		}
	}

	public int getLastPid() {
		return lastPid;
	}

	public void addChangeListner(String name,PropertyChangeListener listner) {		
		listners.computeIfAbsent(name, n -> new CopyOnWriteArrayList<>()).add(listner);		
	}

	public void removePropertyChangeListener(PropertyChangeListener l) {
		for(String name: listners.keySet()) {
			List<PropertyChangeListener> ll = listners.get(name);
			if( ll != null) {
				ll.remove(l);
			}
		}
	}

	public InputStream getStdIn() {
		return stdIn;
	}

	public void setStdIn(InputStream stdIn) {
		this.stdIn = stdIn;
	}

	public PrintStream getStdOut() {
		return stdOut;
	}

	public void setStdOut(PrintStream stdOut) {
		this.stdOut = lfStream(stdOut);
	}

	/**
	 * A stream handed to the console, with println ending lines in LF as everything the shell writes
	 * does. The process's own System.out and System.err, and the shell's own, are left as they are:
	 * which of them a stream is decides whether a program inherits the terminal.
	 */
	private static PrintStream lfStream(PrintStream ps) {
		if( ps == null || ps == System.out || ps == System.err || ps == System_out || ps == System_err ) {
			return ps;
		}
		return LfPrintStream.of(ps);
	}

	public PrintStream getStdErr() {
		return stdErr;
	}

	public void setStdErr(PrintStream stdErr) {
		this.stdErr = lfStream(stdErr);
	}

	public DebugContext getDebugContext() {
		return debugContext;
	}

	public void setDebugContext(DebugContext debugContext) {
		this.debugContext = debugContext;
	}

	/** started as a login shell (-l, --login): the profile files at the start, ~/.fsh_logout at the end */
	public boolean isLogin;
	/** where the commands come from, for $-: 'c' (-c), 's' (standard input) or 0 (a script file) */
	public char readsFrom;

	/** the script file the shell runs (BASH_SOURCE's main frame), or null (-c, standard input) */
	public String scriptFile;

	/**
	 * Start as bash starts with these arguments (see Invocation): the options, $0 and the
	 * positional parameters, interactive or not, the startup files; then run -c's command, the
	 * script file, or the commands on standard input (unless it is interactive: the caller then
	 * reads them, see run).
	 * @return the status
	 */
	public int execute(String ... args) {
		Invocation inv;
		try {
			inv = Invocation.parse(args);
		} catch (Invocation.Bad e) {
			stdErr.println("fsh: "+e.getMessage());
			if( e.getMessage().endsWith("invalid option")) {
				stdErr.println(Invocation.USAGE);
			}
			return 2;
		}
		if( inv.nativeStatus ) {
			stdOut.print(NativeStatus.report());
			return 0;
		}
		if( inv.help || inv.version ) {
			stdOut.println("fsh, version "+VERSION);
			if( inv.version ) {
				// the commit and build time of fsh, then of every Parley jar in it
				stdOut.println(BuildInfo.versionReport("parley-fsh"));
			}
			if( inv.help ) {
				stdOut.println(Invocation.USAGE);
			}
			return 0;
		}
		// SHELLOPTS and BASHOPTS in the environment: the options they name are on, as in bash
		Object inherited = envGet("SHELLOPTS");
		for(String n : inherited == null ? new String[0] : inherited.toString().split(":")) {
			Option option = n.isEmpty() ? null : Option.find(n);
			if( option != null && option != Option.Unsupported && option != Option.Option && n.length() > 1 ) {
				setOption(option, true);
			}
		}
		inherited = envGet("BASHOPTS");
		for(String n : inherited == null ? new String[0] : inherited.toString().split(":")) {
			if( shellOptions.containsKey(n)) {
				executeQuietly("shopt -s "+n);
			}
		}
		for(String [] o : inv.options) {
			boolean on = o[1].equals("-");
			if( o[0].startsWith("shopt ")) {
				String n = o[0].substring(6);
				if( !shellOptions.containsKey(n)) {
					// as bash says it, and the shell does not start
					stdErr.println("fsh: line 0: "+n+": invalid shell option name");
					return 2;
				}
				executeQuietly("shopt "+(on ? "-s " : "-u ")+n);
				continue;
			}
			Option option = Option.find(o[0]);
			if( option == Option.Unsupported || option == Option.Option ) {
				if( o[0].length() == 1 ) {
					stdErr.println("fsh: "+o[1]+o[0]+": invalid option");
					stdErr.println(Invocation.USAGE);
				} else {
					// as bash says it
					stdErr.println("fsh: line 0: fsh: "+o[0]+": invalid option name");
				}
				return 2;
			}
			setOption(option, on);
		}
		isLogin = inv.login;
		shellOptions.put("login_shell", isLogin);

		FshList params = new FshList();
		if( inv.command != null ) {
			// -c command [name [arguments]]: name is $0
			readsFrom = 'c';
			// (with no name: how the shell was called, if the launcher says so (parley.fsh.argv0), as bash's argv[0])
			params.add(inv.args.isEmpty() ? System.getProperty("parley.fsh.argv0", "fsh") : inv.args.get(0));
			for (int i = 1; i < inv.args.size(); i++) {
				params.add(inv.args.get(i));
			}
		} else if( inv.file != null ) {
			params.add(inv.file);
			params.addAll(inv.args);
			scriptFile = inv.file;
		} else {
			readsFrom = 's';
			params.add("fsh");
			params.addAll(inv.args);
		}
		Object argv0 = envGet("BASH_ARGV0");
		if( argv0 != null ) {
			// (BASH_ARGV0 in the environment: it is $0, as assigning it is)
			params.set(0, argv0.toString());
		}
		setPositionalParameters(true, params);

		// interactive: -i, or commands from standard input that is the keyboard
		isInteractive = inv.interactive || (inv.command == null && inv.file == null && isKeyboard(stdIn));
		if( inv.command != null ) {
			// the -c command, as bash keeps it
			variables.put("BASH_EXECUTION_STRING", inv.command);
		}
		if( isInteractive ) {
			// (completion's, as bash's line editor sets it)
			variables.put("COMP_WORDBREAKS", " \t\n\"'@><=;|&(:");
			// (once: what is limited here, so a shell that seems broken says why)
			String notice = NativeStatus.notice();
			if( notice != null && hosted == null && inv.command == null && inv.file == null ) {
				stdErr.println(notice);
			}
		}
		if( !envHas("SHELL") && !variables.containsKey("SHELL")) {
			// the user's login shell, as bash sets it when the environment has none
			String shell = loginShell();
			if( shell != null ) {
				variables.put("SHELL", shell);
			}
		}
		// (-n stays on in a shell -i makes interactive, as in bash; set -n there does nothing)
		noExecAtStart = inv.interactive && isOptionEnabled(Option.NoExec);
		if( isInteractive ) {
			// history expansion (!!, !$ ...) and the history are on in an interactive shell, as in bash
			options.add(Option.HistExpand);
			options.add(Option.History);
			options.add(Option.Emacs);
			if( NativeKeyboard.terminal()) {
				// job control
				options.add(Option.Monitor);
			} else if( hosted == null && !hasControllingTerminal()) {
				// as bash says it when it has no terminal for its jobs, with the shell's process group
				long group;
				try {
					group = NativeKeyboard.pgrp();
				} catch (UnsatisfiedLinkError e) {
					group = ProcessHandle.current().pid();
				}
				stdErr.println("fsh: cannot set terminal process group ("+group+"): Inappropriate ioctl for device");
				stdErr.println("fsh: no job control in this shell");
			}
		} else {
			// as bash: a shell that is not interactive has no PS0-PS3, history variables or histchars
			for(Prompt p : new Prompt[] {Prompt.BeforeExecute, Prompt.Primary, Prompt.Secondary, Prompt.Select}) {
				if( !envHas(p.name)) {
					variables.remove(p.name);
				}
			}
			variables.remove(VARIABLE_HISTCHARS);
			if( !historyFromEnvironment ) {
				envRemove(VARIABLE_HISTSIZE);
				envRemove(VARIABLE_HISTFILE);
			}
		}
		// the shell starts now, set up (the JVM takes a while to): $SECONDS counts from here
		secondsStart = System.currentTimeMillis()/1000;
		runStartupFiles(inv);
		if( inv.restricted ) {
			// (-r: restricted once the startup files have run, as in bash)
			setRestricted();
		}
		if( inv.prettyPrint && !isInteractive ) {
			// --pretty-print: the commands are printed as bash prints them, not run
			prettyPrint = true;
		}

		if( inv.command != null ) {
			inCommandString = true;
			try {
				return runCommands(inv.command);
			} finally {
				inCommandString = false;
			}
		}
		if( inv.file != null ) {
			return runFile(inv.file);
		}
		if( isInteractive ) {
			return status();
		}
		return runStandardInput();
	}

	/** after execute: the shell goes on to read typed commands (run) */
	public boolean readsTypedCommands() {
		return isInteractive && readsFrom == 's' && !stopping;
	}

	/** the option letters of $-, in bash's order (h is always on; i and m in an interactive shell) */
	/**
	 * set -r (or rbash's -r): a restricted shell, as bash's: no cd, no / in command names, no
	 * output redirects, PATH SHELL ENV BASH_ENV HISTFILE readonly; it cannot be undone.
	 */
	public boolean restricted;

	public void setRestricted() {
		if( !restricted ) {
			restricted = true;
			for(String n : List.of("PATH", "SHELL", "ENV", "BASH_ENV", "HISTFILE")) {
				setReadonly(n);
			}
		}
	}

	public String optionFlags() {
		StringBuilder ret = new StringBuilder();
		List<Option> on = getOptions();
		for(char c : "abefhikmnprtuvxBCEHPT".toCharArray()) {
			boolean set;
			switch (c) {
			case 'i': set = isInteractive; break;
			case 'r': set = restricted; break;
			default: {
				Option o = Option.find(String.valueOf(c));
				set = o != Option.Unsupported && on.contains(o);
			}
			}
			if( set ) {
				ret.append(c);
			}
		}
		if( readsFrom != 0 ) {
			ret.append(readsFrom);
		}
		return ret.toString();
	}

	/**
	 * The startup files, as bash reads its own: a login shell /etc/profile, then the first of
	 * ~/.fsh_profile, ~/.fsh_login and ~/.profile (not with --noprofile); an interactive shell
	 * that is not a login shell ~/.fshrc (or --rcfile's; not with --norc); a shell that is not
	 * interactive the file $FSH_ENV names.
	 */
	public void runStartupFiles(Invocation inv) {
		if( isLogin ) {
			if( !inv.noprofile ) {
				sourceStartup("/etc/profile");
				for(String name : new String[] {".fsh_profile", ".fsh_login", ".profile"}) {
					if( sourceStartup(home(name))) {
						break;
					}
				}
			}
		} else if( isInteractive ) {
			if( !inv.norc ) {
				if( inv.rcfile != null ) {
					sourceStartup(inv.rcfile);
				} else {
					loadProfile();
				}
			}
		} else {
			ShellContext sc = new ShellContext(this);
			Object env = sc.getVariable("FSH_ENV");
			if( env != null && !env.toString().isEmpty()) {
				String path;
				try {
					// as BASH_ENV: its value is expanded
					path = us.bringardner.fsh.exec.Executor.expandWord(sc, env.toString());
				} catch (Exception e) {
					path = env.toString();
				}
				sourceStartup(path);
			}
		}
	}

	/**
	 * A hosted shell's startup: ~/.fshrc from the shell's own file system (its / is the person's folder, not the
	 * server's disk, so the usual startup files, read from the disk, don't apply). Nothing is typed meanwhile.
	 *
	 * @return true if there was a file to run
	 */
	public boolean runHostedStartup() {
		if( hosted == null ) {
			return false;
		}
		try {
			FileSource file = homeDir.getChild(".fshrc");
			if( !file.exists() || !file.isFile() ) {
				return false;
			}
			InputStream in = stdIn;
			stdIn = new java.io.ByteArrayInputStream(new byte[0]);
			try {
				executeQuietly("source "+singleQuoted(file.getAbsolutePath()));
			} finally {
				stdIn = in;
			}
			return true;
		} catch (Exception e) {
			getStdErr().println("fsh: .fshrc: "+e.getMessage());
			return false;
		}
	}

	/** a file in HOME */
	private String home(String name) {
		Object home = new ShellContext(this).getVariable("HOME");
		return (home == null ? System.getProperty("user.home") : home.toString())+"/"+name;
	}

	/** source path if it is a readable file; true if it is */
	private boolean sourceStartup(String path) {
		java.io.File f = new java.io.File(path);
		if( !f.isAbsolute()) {
			try {
				f = new java.io.File(getCurrentDirectory().getAbsolutePath(), path);
			} catch (Exception e) {
			}
		}
		if( !f.isFile() || !f.canRead()) {
			return false;
		}
		InputStream in = stdIn;
		boolean shared = isKeyboard(in) || in instanceof ProcessStdin || in instanceof SharedInput;
		if( !shared ) {
			// input that is not shared (an ssh channel): a program the file runs would take what
			// is typed meanwhile, so it has none
			stdIn = new java.io.ByteArrayInputStream(new byte[0]);
		}
		try {
			executeQuietly("source "+singleQuoted(f.getPath()));
		} finally {
			stdIn = in;
		}
		return true;
	}

	/** run code as part of starting or leaving (not a script: its end does not run the EXIT trap) */
	private void executeQuietly(String code) {
		executeDepth++;
		try {
			executeScript0(code, 1);
		} finally {
			executeDepth--;
		}
	}

	private static String singleQuoted(String s) {
		return "'"+s.replace("'", "'\\''")+"'";
	}

	/** a login shell is leaving: ~/.fsh_logout, once */
	public void runLogout() {
		// as bash: an interactive login shell, or a login shell's exit builtin
		if( isLogin && !loggedOut && (isInteractive || exitBuiltinRan)) {
			loggedOut = true;
			sourceStartup(home(".fsh_logout"));
		}
	}

	private boolean loggedOut;
	/** the exit builtin ended the shell */
	private volatile boolean exitBuiltinRan;

	/**
	 * fsh file: the file's commands, with $0 the file. As bash, a name with no / that is not in
	 * the current directory is looked for in PATH.
	 */
	private int runFile(String name) {
		try {
			ShellContext sc = new ShellContext(this);
			FileSource file = sc.getFileSource(name);
			if( !file.exists() && !name.contains("/")) {
				FileSource found = us.bringardner.fsh.exec.Programs.which(name, sc);
				if( found != null ) {
					file = found;
				}
			}
			java.io.File local = new java.io.File(name);
			if( !file.exists() && local.isAbsolute() && local.isFile()) {
				// the command line names a local file (the shell's files may be another file system)
				String text = us.bringardner.fsh.RawUtf8.toText(java.nio.file.Files.readAllBytes(local.toPath()));
				return runCommands(text);
			}
			if( !file.exists()) {
				stdErr.println("fsh: "+name+": No such file or directory");
				return 127;
			}
			if( file.isDirectory()) {
				// (as bash: the script's name is $0 already)
				stdErr.println(name+": "+name+": Is a directory");
				return 126;
			}
			byte [] bytes;
			try (InputStream in = file.getInputStream()) {
				bytes = RawUtf8.readAll(in);
			}
			if( isBinary(bytes)) {
				stdErr.println(name+": "+name+": cannot execute binary file");
				return 126;
			}
			String text = us.bringardner.fsh.RawUtf8.toText(bytes);
			return runCommands(text);
		} catch (IOException e) {
			stdErr.println("fsh: "+name+": "+e.getMessage());
			return 126;
		}
	}

	/** the process has a terminal (/dev/tty opens) */
	private static boolean hasControllingTerminal() {
		if( java.io.File.separatorChar == '\\' ) {
			return true;
		}
		try (java.io.RandomAccessFile tty = new java.io.RandomAccessFile("/dev/tty", "r")) {
			return true;
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	/** set -v: the lines as they were read, on standard error (as bash shows them) */
	private static void verbose(java.io.PrintStream err, String code) {
		err.print(code.endsWith("\n") ? code : code+"\n");
		err.flush();
	}

	/** bash's check_binary_file: a NUL in the first line (of the first 80 bytes) */
	static boolean isBinary(byte [] bytes) {
		for (int i = 0; i < Math.min(80, bytes.length); i++) {
			if( bytes[i] == '\n' ) {
				return false;
			}
			if( bytes[i] == 0 ) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Commands from standard input (not a terminal): read a line at a time, and each command run
	 * once it is whole, as bash does, so what the commands read from standard input is the
	 * lines after them.
	 */
	private int runStandardInput() {
		InputStream in = stdIn;
		// (from the shell's standard input as it is now: after exec 0<file the commands come from
		// file, as in bash)
		return runCommands(() -> readRawLine(commandsContext != null && commandsContext.stdin != null ? commandsContext.stdin : in));
	}

	/** -c's command, or a script's text: a command at a time, as bash runs them */
	private int runCommands(String text) {
		unterminated = !text.isEmpty() && !text.endsWith("\n");
		java.util.Iterator<String> lines = java.util.Arrays.asList(text.split("\n", -1)).iterator();
		if( text.endsWith("\n")) {
			// (no empty last line)
			java.util.List<String> all = new java.util.ArrayList<>(java.util.Arrays.asList(text.split("\n", -1)));
			all.remove(all.size()-1);
			lines = all.iterator();
		}
		java.util.Iterator<String> it = lines;
		return runCommands(() -> it.hasNext() ? it.next() : null);
	}

	/** true while -c's command runs (its syntax errors say -c:, as bash's) */
	public volatile boolean inCommandString;

	/**
	 * Run the commands of the lines next gives (null at the end), each once it is whole: a
	 * syntax error ends it (status 2), as it ends bash's script. The EXIT trap runs at the end.
	 */
	private int runCommands(java.util.function.Supplier<String> next) {
		commandsContext = null;
		executeDepth++;
		try {
			StringBuilder code = new StringBuilder();
			int line = 0;
			int first = 1;
			String ahead = null;
			// code is not whole, and a line with one of these words may end it (null: any line)
			java.util.Set<String> closers = null;
			// the lines added since code was last parsed
			int unchecked = 0;
			while( !stopping ) {
				String l = ahead != null ? ahead : next.get();
				ahead = null;
				if( l == null ) {
					String rest = code.toString();
					if( rest.endsWith("\\\n") && (rest.length()-rest.replaceAll("\\\\+\n$", "").length()) % 2 == 0 ) {
						if( unterminated ) {
							// echo x\ with no newline after it: the backslash is a character, as in bash
							rest = rest.substring(0, rest.length()-1);
						} else {
							// a backslash-newline at the very end is dropped, as bash drops it
							rest = rest.substring(0, rest.length()-2)+"\n";
						}
					}
					if( !rest.isBlank()) {
						// (an unfinished command: its syntax error, status 2)
						int status = runChunk(rest, first);
						status(status < 0 ? 2 : status);
					}
					prettyEmpty();
					break;
				}
				line++;
				if( code.length() == 0 && l.isBlank()) {
					first = line+1;
					prettyEmpty();
					continue;
				}
				if( !isInteractive && isOptionEnabled(Option.HistExpand) && isOptionEnabled(Option.History)
						&& (l.indexOf('!') >= 0 || l.startsWith("^")) && !us.bringardner.fsh.syntax.Parser.inHereDocument(code.toString())) {
					// set -H with the history on in a script: each line is history-expanded as it is read
					List<String> commands = new ArrayList<>();
					for(HistoryEntry e : history) {
						commands.add(e.command);
					}
					HistoryExpansion.Result r = HistoryExpansion.expand(l, commands, historyBase, isOptionEnabled(Option.Posix));
					if( commandsContext == null ) {
						commandsContext = scriptContext();
					}
					if( r.error != null ) {
						// (said, and the line is not run)
						commandsContext.line = line;
						commandsContext.error(r.error);
						status(1);
						if( code.length() == 0 ) {
							first = line+1;
						}
						continue;
					}
					if( r.changed ) {
						commandsContext.stderr.println(r.line);
						l = r.line;
						if( r.printOnly ) {
							rememberCommand(l);
							if( code.length() == 0 ) {
								first = line+1;
							}
							continue;
						}
					}
				}
				code.append(l);
				boolean continued = (l.length()-l.replaceAll("\\\\+$", "").length()) % 2 == 1;
				if( continued ) {
					// a backslash at the end: the next line goes on with it, but with none (and no
					// newline after it) the backslash is a character, as in bash
					ahead = next.get();
					if( ahead != null || !unterminated ) {
						code.append('\n');
					}
					if( ahead != null ) {
						// (not whole yet: the next line is part of it)
						continue;
					}
				} else {
					code.append('\n');
				}
				// (a long compound command (a function of a thousand lines) is not parsed again for
				// each of its lines: only once a line may end it, and every 256 lines)
				if( closers != null && !us.bringardner.fsh.syntax.Parser.mayClose(l, closers) && ++unchecked < 256 ) {
					continue;
				}
				unchecked = 0;
				us.bringardner.fsh.syntax.Parser.Completeness whole = us.bringardner.fsh.syntax.Parser.completeness(code.toString());
				closers = whole.complete() ? null : whole.closers();
				if( whole.complete()) {
					int status = runChunk(code.toString(), first);
					if( status < 0 ) {
						// a syntax error ends the script
						status(2);
						break;
					}
					status(status);
					code.setLength(0);
					first = line+1;
					if( isOptionEnabled(Option.ExitAfterOne)) {
						// set -t: the shell ends after the command it was read in
						break;
					}
				}
			}
		} finally {
			if( --executeDepth == 0 ) {
				runExitTrap();
			}
		}
		return status();
	}

	/** run a whole command; -1 if it has a syntax error (reported) */
	/** the context the commands of runCommands run in */
	private ShellContext commandsContext;

	/** the commands a script has read (\# in a prompt) */
	private int scriptCommandsRead;

	/** fsh -in: commands are read, not run, though the shell is interactive */
	public boolean noExecAtStart;

	/** --pretty-print: print the commands, not run them */
	private boolean prettyPrint;
	/** --pretty-print: the last thing printed was an empty line (for nothing read) */
	private boolean prettyNewline;

	/** --pretty-print: nothing was read (an empty line, a comment, the end): one empty line */
	private void prettyEmpty() {
		if( prettyPrint && !prettyNewline ) {
			stdOut.println();
			prettyNewline = true;
		}
	}

	private int runChunk(String code, int firstLine) {
		if( commandsContext == null ) {
			commandsContext = scriptContext();
		}
		if( prettyPrint ) {
			try {
				String text = us.bringardner.fsh.exec.Executor.prettyText(code, firstLine);
				if( text == null ) {
					prettyEmpty();
				} else {
					stdOut.println(text);
					stdOut.flush();
					prettyNewline = false;
				}
				return 0;
			} catch (us.bringardner.fsh.syntax.SyntaxError e) {
				executeScript0(code, firstLine, commandsContext);
				return -1;
			}
		}
		if( !isInteractive && !onlyComments(code)) {
			// (\# in a prompt: the commands read so far, as bash counts them in a script)
			commandNumber = ++scriptCommandsRead+1;
		}
		if( onlyComments(code)) {
			// (comment lines run nothing: $? stays, as in bash; they are kept in the history)
			int keep = getLastExitCode();
			executeScript0(code, firstLine, commandsContext);
			return keep;
		}
		try {
			us.bringardner.fsh.syntax.Parser.parse(code, firstLine);
		} catch (us.bringardner.fsh.syntax.SyntaxError e) {
			executeScript0(code, firstLine, commandsContext);
			return e.recoverable ? 1 : -1;
		}
		return executeScript0(code, firstLine, commandsContext);
	}

	/** text that is only blank lines and comments */
	private static boolean onlyComments(String code) {
		for(String line : code.split("\n")) {
			String t = line.strip();
			if( !t.isEmpty() && !t.startsWith("#")) {
				return false;
			}
		}
		return true;
	}

	/** the text's last line had no newline after it */
	private boolean unterminated;

	/** a line of in without its newline, read a byte at a time (nothing after it is taken); null at the end */
	private String readRawLine(InputStream in) {
		java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
		try {
			int b;
			while( (b = in.read()) >= 0 ) {
				if( b == '\n' ) {
					return us.bringardner.fsh.RawUtf8.toText(line.toByteArray());
				}
				line.write(b);
			}
		} catch (IOException e) {
		}
		unterminated = line.size() > 0;
		return line.size() > 0 ? us.bringardner.fsh.RawUtf8.toText(line.toByteArray()) : null;
	}

	public void setPositionalParameters(boolean isMain, List<Object> args) {
		Object zero = positionalParameters.get(0);
		positionalParameters.clear();
		if(!isMain) {
			positionalParameters.add(zero);
		}

		for (Object o : args) {
			positionalParameters.add(o);				
		}
	}

	FileSource homeDir ;
	public ConsoleState state;

	/** functions from the environment (BASH_FUNC_name%%), defined when the console is made */
	private final Map<String,String> importedFunctions = new java.util.LinkedHashMap<>();

	/** define the functions bash (or fsh) exported to this one, exported again */
	private void importFunctions() {
		for(Map.Entry<String,String> e : importedFunctions.entrySet()) {
			if( !e.getKey().matches("[A-Za-z_][A-Za-z0-9_.:-]*")) {
				continue;
			}
			try {
				ShellContext sc = new ShellContext(this);
				sc.stderr = new PrintStream(java.io.OutputStream.nullOutputStream(), false, us.bringardner.fsh.RawUtf8.CHARSET);
				String code = e.getKey()+" "+e.getValue();
				// only a function definition, and nothing after it (bash's fix for CVE-2014-6271)
				us.bringardner.fsh.syntax.Ast.Sequence seq = us.bringardner.fsh.syntax.Parser.parse(code);
				if( seq.items.size() != 1 || seq.items.get(0).background || seq.items.get(0).command.pipelines.size() != 1
						|| seq.items.get(0).command.pipelines.get(0).commands.size() != 1
						|| !(seq.items.get(0).command.pipelines.get(0).commands.get(0) instanceof us.bringardner.fsh.syntax.Ast.FunctionDef)
						|| !((us.bringardner.fsh.syntax.Ast.FunctionDef) seq.items.get(0).command.pipelines.get(0).commands.get(0)).name.equals(e.getKey())) {
					continue;
				}
				us.bringardner.fsh.exec.Executor.run(sc, code);
				ShellFunction f = getFunction(e.getKey());
				if( f != null ) {
					f.setExported(true);
				}
			} catch (Exception ex) {
				// a function that does not parse is left out, as bash does
			}
		}
		importedFunctions.clear();
	}

	/**
	 * The environment of a program: the exported variables, and the exported functions as bash
	 * passes them (BASH_FUNC_name%%=() { ... }).
	 */
	public Map<String,String> programEnvironment(ShellContext ctx) {
		Map<String,String> env = new java.util.LinkedHashMap<>();
		for(Map.Entry<String,Object> e : ctx.getEnvironmentVariables().entrySet()) {
			Object v = ctx.exportedValue(e.getKey(), e.getValue());
			if( v != null && (e.getKey().equals("SHELLOPTS") || e.getKey().equals("BASHOPTS"))) {
				// (exported, they are the options as they are now: set -o noglob after export SHELLOPTS)
				Object now = ctx.getVariable(e.getKey());
				v = now != null ? now : v;
			}
			if( v != null ) {
				env.put(e.getKey(), ""+v);
			}
		}
		for(ShellFunction f : getFunctions().values()) {
			if( f.isExported() && !f.getName().contains("=")) {
				env.put("BASH_FUNC_"+f.getName()+"%%", exportedBody(f));
			}
		}
		return env;
	}

	/** "() {  first;\n second\n}": a function's body as bash puts it in the environment */
	public static String exportedBody(ShellFunction f) {
		if( f.exportedBody() != null ) {
			return f.exportedBody();
		}
		String [] lines = f.declaration().split("\n");
		StringBuilder ret = new StringBuilder("() {  ");
		// lines: "f () ", "{ ", the commands (indented 4), "}" and maybe its redirects
		for (int i = 2; i < lines.length-1; i++) {
			String line = lines[i].startsWith("    ") ? lines[i].substring(4) : lines[i];
			ret.append(i == 2 ? "" : " ").append(line).append(i < lines.length-2 ? "\n" : "");
		}
		return ret.append("\n").append(lines[lines.length-1]).toString();
	}

	public Console() {
		// (trap -p shows the signals ignored when the shell started)
		addIgnoredAtStart();
		us.bringardner.fsh.syntax.Parser.posixMode = () -> isOptionEnabled(Option.Posix);
		// (fsh, unlike bash, expands aliases in scripts without shopt -s expand_aliases)
		us.bringardner.fsh.syntax.Parser.aliases = n -> {
			Object v = getAliases().get(n);
			return v == null ? null : v.toString();
		};
		try {
			environmentVariables.putAll(System.getenv());
			// macOS sets __CF_USER_TEXT_ENCODING in the process (as the JVM starts): only one the
			// shell was given is the environment's (and its programs')
			// the open-files limit the shell was given, which a native image raises as it starts
			// (its launcher, macos/fsh-native.c, notes it): put back, for the shell's programs
			Object nofile = envRemove("FSH_NOFILE");
			if( nofile != null && NativeKeyboard.isAvailible()) {
				String n = nofile.toString();
				try {
					if( n.equals("unlimited") || n.matches("[0-9]{1,18}")) {
						NativeKeyboard.setOpenFilesLimit(n.equals("unlimited") ? -1 : Long.parseLong(n));
					}
				} catch (UnsatisfiedLinkError e) {
				}
			}
			if( Boolean.getBoolean("parley.fsh.cfAbsent")) {
				// (the launcher saw it was not given: fshexec -j)
				envRemove("__CF_USER_TEXT_ENCODING");
			} else if( envHas("__CF_USER_TEXT_ENCODING") && NativeKeyboard.isAvailible()) {
				try {
					if( NativeKeyboard.startedWith("__CF_USER_TEXT_ENCODING") == 0 ) {
						envRemove("__CF_USER_TEXT_ENCODING");
					}
				} catch (UnsatisfiedLinkError e) {
					// (a library from before it had it)
				}
			}
			// an inherited OLDPWD stays only if it is a directory, as in bash
			Object oldpwd = envGet(VARIABLE_OLDPWD);
			if( oldpwd != null && !new java.io.File(oldpwd.toString()).isDirectory()) {
				envRemove(VARIABLE_OLDPWD);
			}
			// functions bash exported (export -f): BASH_FUNC_name%%=() { ... }
			for(String key : new java.util.ArrayList<>(environmentVariables.keySet())) {
				if( key.startsWith("BASH_FUNC_") && key.endsWith("%%")) {
					importedFunctions.put(key.substring(10, key.length()-2), ""+envRemove(key));
				}
			}
			if( defaultPath !=null) {
				envPut(PATH, getDefaultPath());
			}
			// (the environment's, as bash keeps them)
			historyFromEnvironment = envHas(VARIABLE_HISTSIZE) || envHas(VARIABLE_HISTFILE);
			if( !envHas(VARIABLE_HISTSIZE)) { envPut(VARIABLE_HISTSIZE, 500); }
			if( !envHas(VARIABLE_HISTFILE)) { envPut(VARIABLE_HISTFILE, "~/.fsh_history"); }


			tree = new VirtualFileSourceFactory();			
			String home = System.getProperty("user.home");
			//  the java environment HOME does not match the java property user.home
			envPut("HOME", home);
			
			FileSource tmp = tree.createFileSource(home);
			homeDir=tmp;
			if( homeDir.exists()) {
				tree.setCurrentDirectory(homeDir);
			}
			variables.put(VARIABLE_PWD, tree.getCurrentDirectory().getAbsolutePath());
			// (OLDPWD is unset until cd, as in bash)
			variables.put(IFS, " \t\n");
			// getopts starts at 1 and says what is wrong, as bash's (OPTIND is an integer)
			variables.put("OPTIND", "1");
			setInteger("OPTIND", true);
			variables.put("OPTERR", "1");
			// with no PATH from the environment, bash's own (not exported)
			if( !envHas(PATH)) {
				variables.put(PATH, "/usr/local/bin:/usr/local/sbin:/usr/bin:/usr/sbin:/bin:/sbin:.");
			}
			// the characters completion splits a line's words at (bash's default)
			if( !envHas("COMP_WORDBREAKS")) {
				variables.put("COMP_WORDBREAKS", " \t\n\"'@><=;|&(:");
			}
			////Primary("PS1"),Secondary("PS2"),Select("PS3"),BeforeExecute("PS0"),EchoCommand("PS4");

			variables.put(Prompt.BeforeExecute.name, "");
			if( !envHas(Prompt.Primary.name)) {
				// (one from the environment stays, as in bash)
				variables.put(Prompt.Primary.name, "\\s-\\v\\$ ");
			}
			if( !envHas(Prompt.Secondary.name)) {
				// (one from the environment stays, as in bash)
				variables.put(Prompt.Secondary.name, "> ");
			}
			if( !envHas(Prompt.Select.name)) {
				// (one from the environment stays, as in bash)
				variables.put(Prompt.Select.name, "#? ");
			}
			if( !envHas(Prompt.EchoCommand.name)) {
				// (one from the environment stays, as in bash)
				variables.put(Prompt.EchoCommand.name, "+ ");
			}
			variables.put(VARIABLE_HISTCHARS, "!^#");
			if( !envHas("TERM")) {
				// (as bash: dumb when the environment has none)
				variables.put("TERM", "dumb");
			}
			// the system it runs on, as bash describes it
			String[] system = systemType();
			variables.put("OSTYPE", system[0]);
			variables.put("HOSTTYPE", system[1]);
			variables.put("MACHTYPE", system[2]);
			if( !envHas("BASH_LOADABLES_PATH")) {
				// bash's default (one from the environment stays, as in bash)
				variables.put("BASH_LOADABLES_PATH", "/usr/local/lib/bash:/usr/lib/bash:/opt/local/lib/bash:/usr/pkg/lib/bash:/opt/pkg/lib/bash:.");
			}
			// SHLVL: one more than the environment's, exported (bash's adjust_shell_level)
			long level = 0;
			try {
				level = Long.parseLong(String.valueOf(envGet("SHLVL")).trim());
			} catch (NumberFormatException e) {
			}
			level = level < 0 ? 0 : level+1;
			if( level >= 1000 ) {
				System.err.println("fsh: warning: shell level ("+level+") too high, resetting to 1");
				level = 1;
			}
			envPut("SHLVL", String.valueOf(level));
			positionalParameters.add("fsh");
			options.add(Option.DoBraceExpantion);
			options.add(Option.Hashall);
			options.add(Option.InteractiveComments);




		} catch (IOException e) {
		}
			importFunctions();
	}

	/**
	 * bind -x: run command with the line being edited in READLINE_LINE and the cursor in
	 * READLINE_POINT; {the line, the cursor} it leaves there
	 */
	public Object[] runBindCommand(String command, String line, int point) {
		ShellContext sc = new ShellContext(this);
		sc.setVariable("READLINE_LINE", line);
		sc.setVariable("READLINE_POINT", String.valueOf(point));
		try {
			runCode(sc, command);
		} catch (Exception e) {
			sc.stderr.println(e.getMessage() != null ? e.getMessage() : e.toString());
		}
		Object l = sc.getVariable("READLINE_LINE");
		Object p = sc.getVariable("READLINE_POINT");
		int at = point;
		try {
			at = Integer.parseInt(String.valueOf(p).trim());
		} catch (NumberFormatException e) {
		}
		sc.unSetVariable("READLINE_LINE");
		sc.unSetVariable("READLINE_POINT");
		return new Object[] {l == null ? "" : l.toString(), at};
	}

	/** the user's login shell (from the user database), or null */
	static String loginShell() {
		String user = System.getProperty("user.name", "");
		try {
			if( systemType()[0].startsWith("darwin")) {
				Process p = new ProcessBuilder("dscl", ".", "-read", "/Users/"+user, "UserShell").redirectErrorStream(true).start();
				String out = new String(p.getInputStream().readAllBytes()).trim();
				if( p.waitFor() == 0 && out.startsWith("UserShell:")) {
					return out.substring("UserShell:".length()).trim();
				}
			} else {
				for(String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of("/etc/passwd"))) {
					String[] f = line.split(":");
					if( f.length >= 7 && f[0].equals(user)) {
						return f[6];
					}
				}
			}
		} catch (Exception e) {
			// (none known)
		}
		return null;
	}

	private static String[] systemTypeCache;

	/** {OSTYPE, HOSTTYPE, MACHTYPE} for this system: darwin25.6.0, x86_64, x86_64-apple-darwin25.6.0 */
	static synchronized String[] systemType() {
		if( systemTypeCache == null ) {
			String os = System.getProperty("os.name", "").toLowerCase();
			String arch = System.getProperty("os.arch", "");
			String host = arch.equals("amd64") ? "x86_64" : arch;
			String ostype;
			String vendor;
			if( os.startsWith("mac") || os.contains("darwin")) {
				String release = null;
				try {
					// (uname(3) from the library: no uname program to start)
					release = NativeKeyboard.isAvailible() ? NativeKeyboard.osRelease() : null;
				} catch (UnsatisfiedLinkError e) {
					// (a library from before it had it)
				}
				if( release == null || release.isEmpty()) {
					release = System.getProperty("os.version", "");
					try {
						Process p = new ProcessBuilder("uname", "-r").redirectErrorStream(true).start();
						String r = new String(p.getInputStream().readAllBytes()).trim();
						if( p.waitFor() == 0 && !r.isEmpty()) {
							release = r;
						}
					} catch (Exception e) {
						// (the product version, then)
					}
				}
				ostype = "darwin"+release;
				vendor = "apple";
			} else if( os.startsWith("linux")) {
				ostype = "linux-gnu";
				vendor = "pc";
			} else if( os.startsWith("windows")) {
				ostype = "msys";
				vendor = "pc";
			} else {
				ostype = os.replace(' ', '-');
				vendor = "unknown";
			}
			systemTypeCache = new String[] {ostype, host, host+"-"+vendor+"-"+ostype};
		}
		return systemTypeCache;
	}

	/** ~/.fshrc: what an interactive shell (not a login shell) runs at the start */
	public void loadProfile() {
		try {

			FileSource file = homeDir.getChild(".fshrc");
			if( !file.exists()) {
				// the name before BjlShell became fsh
				FileSource old = homeDir.getChild(".fsshrc");
				if( old.exists()) {
					file = old;
				}
			}
			if( file.exists()) {
				sourceStartup(file.getAbsolutePath());
			}

		} catch (Exception e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}

	}

	/** registers cmd as one of the UTILITIES */
	private static void registerUtility(ShellCommand cmd) {
		registerCommand(cmd);
		UTILITIES.add(cmd.getName());
	}

	private static void registerCommand(ShellCommand cmd) {
		try {
			Class<? extends ShellCommand> cls = cmd.getClass();
			Constructor<? extends ShellCommand> con = cls.getConstructor();
			commands.put(cmd.getName(), con);
		} catch (NoSuchMethodException e) {
			e.printStackTrace();
		}		
	}


	/**
	 * Connects the folder f at at, an absolute path: in a local folder or in another
	 * connection, not / and not where a connection is already.
	 *
	 * @return false if it can't be connected there
	 */
	public boolean connectAt(FileSource f, String at) throws IOException {
		if(at == null || at.isEmpty() || at.charAt(0) != '/' && !VirtualFileSourceFactory.isDrivePath(at)){
			throw new IOException("a connection is at a path such as /sftp (or C:/sftp on Windows): "+at);
		}
		return tree.connectAt(at, DelegatingFileSource.unwrap(f));
	}

	/**
	 * Makes dir the current directory. A folder of another file system (memory, sftp...) is not in
	 * the shell's tree, where / is the local file system, so that file system is first connected at
	 * /<type> (/memory, /memory2...) and the shell starts in the same folder there.
	 */
	public void startIn(FileSource dir) throws IOException {
		FileSourceFactory f = dir.getFileSourceFactory();
		if( dir instanceof DelegatingFileSource || f == null || f == FileSourceFactory.getDefaultFactory() || f == tree ) {
			setCurrentDirectory(dir);
			return;
		}
		FileSource root = dir;
		for(FileSource p = dir.getParentFile(); p != null; p = p.getParentFile()) {
			root = p;
		}
		String base = "/"+f.getTypeId().replaceAll("[^A-Za-z0-9_.-]", "_");
		String at = base;
		for(int n = 2; tree.connectionAt(at) != null && tree.connectionAt(at) != root; n++) {
			at = base+n;
		}
		if( tree.connectionAt(at) == null && !connectAt(root, at) ) {
			setCurrentDirectory(dir);
			return;
		}
		String rootPath = root.getAbsolutePath().replace('\\', '/');
		String rel = dir.getAbsolutePath().replace('\\', '/');
		rel = rel.startsWith(rootPath) ? rel.substring(rootPath.length()) : rel;
		setCurrentDirectory(tree.createFileSource(at+(rel.startsWith("/") || rel.isEmpty() ? "" : "/")+rel));
	}

	/** the shell's connections: the path each is at, and the folder connected there, by path */
	public Map<String, FileSource> connections() throws IOException {
		return tree.connections();
	}

	public FileSourceFactory getTree() {
		return tree;
	}

	public FshList getPositionalParameters() {
		FshList ret = new FshList();
		for(int idx=1,sz=positionalParameters.size(); idx < sz; idx++ ) {
			ret.add(positionalParameters.get(idx));
		}

		return ret;
	}

	public int getTerminalWidth() {
		Integer ret = (Integer) getVariable(VARIABLE_TERMINAL_WIDTH);
		if( ret == null ) {
			ret = 150;
		}
		return ret;
	}

	public void setTerminalWidth(int w) {
		variables.put(VARIABLE_TERMINAL_WIDTH, w);
	}

	public boolean isForceHeadless() {
		return forceHeadless;
	}


	public void setForceHeadless(boolean forceHeadless) {
		this.forceHeadless = forceHeadless;
	}



	public void run() {
		KeyboardReader kb = getKeyboadReader(true);
		if( kb instanceof NativeKeyboard ) {
			try (NativeKeyboard nk = (NativeKeyboard) kb) {
				// a typed backslash stays in the command, as in bash's line editor (the parser reads
				// it, and one at the end of a line asks for the next)
				nk.setHonorEscape(false);
				nk.setLineEditing(true);
			} catch (IOException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
		}
		if( !(kb instanceof NativeKeyboard) && !isOptionEnabled(Option.History) ) {
			// a shell in a window of a program (the viewer's terminal): its standard input is not the
			// process's, but lines are typed, so it keeps a history for the up arrow
			windowShell = true;
			// (Console.main loads them when fsh starts on its own; this shell was started by another program)
			loadPlugins(restricted);
			options.add(Option.HistExpand);
			options.add(Option.History);
		}
		stdOut = kb.getStdOut();
		stdErr = kb.getStdErr();
		stdIn =  kb.getStdIn();

		readHistory();
		if( kb instanceof NativeKeyboard ) {
			// the line editor's keys, as readline's: $INPUTRC, else ~/.inputrc, else /etc/inputrc
			Object inputrc = shellOrEnvironment("INPUTRC");
			ShellContext rc = new ShellContext(this);
			String file = inputrc != null && !inputrc.toString().isEmpty() ? inputrc.toString() : expandHome("~/.inputrc");
			try {
				if( !rc.getFileSource(file).exists() && inputrc == null ) {
					file = "/etc/inputrc";
				}
			} catch (IOException e) {
			}
			Bind.readFile(rc, file);
			applyEditingMode();
		}
		started = running = true;
		watchKeyboard(kb);

		while(running && !stopping) {
			try {
				IJob job = readLineToJob(kb);
				int exitCode = waitForeground(job, true);
				setLastExitCode(exitCode);
				if( isOptionEnabled(Option.ExitAfterOne)) {
					// set -t: one command, then the end
					Console.exit(this, exitCode);
				}
				if( exitCode!=0 && isOptionEnabled(Option.ExitImediately)) {
					Console.exit(this,exitCode);
				}
			} catch (Exception e) {
				e.printStackTrace();
			}
		}
		NativeKeyboard.controlKeys = null;
		// as bash leaves: its stopped jobs get SIGHUP (and SIGCONT, so they see it)
		for(IJob job : jobManager.getJobs()) {
			if( job.getState() == JobState.Suspended && !job.isIgnoreSignal(ConsoleSignal.Hup)) {
				job.signalJob(1);
			}
		}
	}

	/** ends of input in a row that IGNOREEOF has passed over */
	private int eofsIgnored;

	/** the jobs in the foreground: the one typed at the prompt, and what fg brought back (last) */
	private final java.util.Deque<IJob> foregroundJobs = new java.util.concurrent.ConcurrentLinkedDeque<>();

	/**
	 * Ctrl-C, Ctrl-Z and Ctrl-\ are keys the shell reads (not signals to it and every program it
	 * started): Ctrl-C ends the foreground job and Ctrl-Z stops it, as the terminal does it for
	 * bash. While a job runs, what is typed is read here, so they are seen when the job does not
	 * read the keyboard; the rest is kept for whoever reads next.
	 */
	private void watchKeyboard(KeyboardReader kb) {
		if( !(kb instanceof NativeKeyboard) || !NativeKeyboard.isAvailible() || !NativeKeyboard.inputIsTerminal()) {
			// (a pipe or file has no keys to watch for: what is in it is the commands')
			return;
		}
		NativeKeyboard.signalKeys(true);
		NativeKeyboard.controlKeys = key -> {
			IJob job = foregroundJobs.peekLast();
			if( job == null || state != ConsoleState.Executing ) {
				return false;
			}
			if( key == NativeKeyboard.CTRL_C ) {
				// as the terminal echoes it
				System.out.print("^C\n");
				System.out.flush();
				Thread t = new Thread(() -> job.signalJob(ProcessSignals.number("INT") < 0 ? 2 : ProcessSignals.number("INT")), "Ctrl-C");
				t.setDaemon(true);
				t.start();
			} else if( key == NativeKeyboard.CTRL_Z ) {
				System.out.print("^Z\n");
				System.out.flush();
				Thread t = new Thread(() -> job.stopJob("TSTP"), "Ctrl-Z");
				t.setDaemon(true);
				t.start();
			}
			// Ctrl-\ is ignored, as bash ignores SIGQUIT
			return true;
		};
		Thread watcher = new Thread(() -> {
			while( running && !stopping ) {
				if( state == ConsoleState.Executing ) {
					NativeKeyboard.pollTyped();
				}
				try {
					Thread.sleep(50);
				} catch (InterruptedException e) {
				}
			}
		}, "keyboard watcher");
		watcher.setDaemon(true);
		watcher.start();
	}

	/**
	 * Wait while job runs in the foreground: until it ends (its status) or is stopped (Ctrl-Z:
	 * 128 + SIGTSTP, and it goes into the job table if it was not there). typed: the command
	 * typed at the prompt (else fg brought it back).
	 */
	private int waitForeground(IJob job, boolean typed) {
		if( !foregroundJobs.contains(job)) {
			foregroundJobs.addLast(job);
		}
		try {
			while( true ) {
				JobState state = job.getState();
				if( state == JobState.Suspended ) {
					// the shell has the terminal again
					for(Object user : job.getTerminalUsers()) {
						NativeKeyboard.reclaimTerminal(user);
					}
					if( !jobManager.contains(job)) {
						addJob(job);
					}
					jobManager.touch(job);
					return ProcessSignals.stoppedStatus();
				}
				if( state == JobState.Termnated || state == JobState.Notified ) {
					break;
				}
				synchronized (jobStateLock) {
					try {
						jobStateLock.wait(50);
					} catch (InterruptedException e) {
					}
				}
			}
			// what it still does as it ends (Ctrl-C: the commands unwinding) comes before the prompt
			Thread t = job.getThread();
			if( t != null && t != Thread.currentThread()) {
				try {
					t.join(2000);
				} catch (InterruptedException e) {
				}
			}
			if( !typed ) {
				jobManager.remove(job);
			}
			return job.getExitCode();
		} finally {
			foregroundJobs.remove(job);
		}
	}

	/** job is in the foreground (on) or not: Ctrl-C and Ctrl-Z are for it, its programs have the terminal */
	public void foreground(IJob job, boolean on) {
		if( on ) {
			foregroundJobs.addLast(job);
		} else {
			foregroundJobs.remove(job);
		}
	}

	/** what runs in ctx may read the keyboard: its job is in the foreground and not stopped */
	public boolean readsKeyboard(ShellContext ctx) {
		IJob job = ctx.job;
		if( job == null || !isInteractive ) {
			return true;
		}
		return job.getState() != JobState.Suspended && foregroundJobs.contains(job);
	}

	/** the command line exit was warned on (There are stopped jobs.), and the line before the current one */
	private IJob exitWarnedOn;
	/** the command line jobs ran on: exit after it does not warn of stopped jobs */
	private IJob jobsListedOn;

	public void jobsListed(IJob line) {
		jobsListedOn = line;
	}
	private IJob previousLine;
	private IJob currentLine;

	/**
	 * exit at the prompt: true (and it does not exit) if there are stopped jobs and the line
	 * before was not an exit that was warned of them, as in bash.
	 */
	public boolean stoppedJobsWarning(IJob line) {
		return exitJobsWarning(line) != null;
	}

	/**
	 * exit with stopped jobs (or running ones, with shopt -s checkjobs) in an interactive shell:
	 * bash's warning (the shell stays, until exit comes again right after); null if it may end
	 */
	public String exitJobsWarning(IJob line) {
		boolean stopped = false;
		boolean running = false;
		for(IJob job : jobManager.getJobs()) {
			stopped |= job.getState() == JobState.Suspended;
			running |= job.getState() == JobState.Running || job.getState() == JobState.Idel;
		}
		boolean check = Boolean.TRUE.equals(getShellOptions().get("checkjobs"));
		if( !stopped && !(check && running) || (previousLine != null && (exitWarnedOn == previousLine || jobsListedOn == previousLine))) {
			return null;
		}
		exitWarnedOn = line;
		return stopped ? "There are stopped jobs." : "There are running jobs.";
	}

	/**
	 * fg: job runs in the foreground again; the shell waits for it.
	 * @return its status, or 128 + SIGTSTP if it is stopped again
	 */
	public int foreground(IJob job) {
		jobManager.touch(job);
		job.setStopNoticeDue(false);
		// its programs that had the terminal have it again
		for(Object user : job.getTerminalUsers()) {
			NativeKeyboard.lendTerminal(user);
		}
		if( job.getProcessGroup() != 0 && !job.getTerminalUsers().isEmpty()) {
			NativeKeyboard.giveTerminal(job.getProcessGroup());
		}
		job.continueJob();
		return waitForeground(job, false);
	}

	private final Object jobStateLock = new Object();

	private IJob readLineToJob(KeyboardReader kb) {
		IJob ret = null;

		while(ret == null) {


			state = ConsoleState.ReadLine;
			if(adminMessage!=null) {
				stdOut.println(adminMessage);
				adminMessage = null;
			}
			// as bash does before a prompt, on standard error: [1]+  Done                    sleep 5
			// (without job control the jobs that are done leave quietly; fsh's window is a terminal)
			List<String> notices = jobManager.notices();
			if( isOptionEnabled(Option.Monitor) || kb instanceof ConsoleFrame ) {
				for(String notice : notices) {
					stdErr.println(notice);
				}
				stdErr.flush();
			}
			stdOut.flush();
			runPromptCommand();
			String code;
			try {
				code = readCommand(kb);
				boolean endOfInput = code == null;
				if( !endOfInput ) {
					eofsIgnored = 0;
				} else {
					Object ignore = new ShellContext(this).getVariable("IGNOREEOF");
					if( ignore != null ) {
						// IGNOREEOF (set -o ignoreeof): that many ends of input in a row are not the end
						int most = 10;
						try {
							most = Integer.parseInt(ignore.toString().trim());
						} catch (NumberFormatException e) {
						}
						if( eofsIgnored++ < most ) {
							stdErr.println("Use \""+(isLogin ? "logout" : "exit")+"\" to leave the shell.");
							stdErr.flush();
							continue;
						}
					}
				}
				if( endOfInput && noExecAtStart && isOptionEnabled(Option.NoExec)) {
					// (-in: exit is not run, but the shell leaves at the end, as bash's)
					stdErr.println("exit");
					Console.exit(this, getLastExitCode());
				}
				if( endOfInput ) {
					// end of input (Ctrl-D): leave like bash does
					code = "exit";
				}
				if( !endOfInput && isOptionEnabled(Option.History)) {
					rememberCommand(code);
				}
				code = code.stripLeading();
				if( !code.isEmpty()) {
					state = ConsoleState.Executing;

					String prompt = getPrompt(Prompt.BeforeExecute);
					if( prompt !=null && !prompt.isEmpty()) {
						stdOut.append(prompt);
					}



					if( isOptionEnabled(Option.PrintLinesAsRead)) {
						verbose(stdErr, code);
					}

					ShellContext sc = new ShellContext(this);

					ret = new ForgroundJob(sc,code);
					commandNumber++;
					previousLine = currentLine;
					currentLine = ret;
					ret.addJobStateChangeListner((job,from,to)->{
						synchronized (jobStateLock) {
							jobStateLock.notifyAll();
						}
					});
					// Ctrl-C and Ctrl-Z reach it from the start
					foregroundJobs.addLast(ret);
					ret.start();
				}

			} catch (NativeKeyboard.LineCancelled e) {
				// Ctrl-C at the prompt
				setLastExitCode(130);
			} catch (IOException e) {
				e.printStackTrace();
			}
		}
		return ret;
	}


	/*
	 * 1/16
	 * 308l stainless
	 * er70s-6 
	 * alum er4043 er5356
	 *  
	 * 
	 */

	public String getPrompt(Prompt prompt) {
		String ret = "";
		Object val = getVariable(prompt.name);
		if( val == null ) {
			// (exported: PS1='$ ' fsh -i)
			val = envGet(prompt.name);
		}
		if( val !=null ) {
			try {
				ret = expandPrompt(new ShellContext(this), ""+val);
			} catch (RuntimeException e) {
				// a bad prompt must not stop the shell (it used to loop forever printing the error)
				ret = ""+val;
			}
		}
		return ret;
	}

	public String strftimeToJava (String val) {
		StringBuilder ret = new StringBuilder();

		char [] chars = val.toCharArray();
		for (int idx = 0; idx < chars.length; idx++) {
			char c = chars[idx];
			if( c == '%') {
				if( idx == chars.length-1) {
					ret.append("'%'");
					continue;
				}
				c = chars[++idx];
				switch (c) {
				// %a	Abbreviated weekday name	Sun
				case 'a': ret.append("E"); 
				break;
				// %A	Full weekday name	Sunday
				case 'A': ret.append("EEEE"); 
				break;

				// %b	Abbreviated month name	Mar
				case 'b': ret.append("MMM"); 
				break;

				// %B	Full month name	March
				case 'B': ret.append("MMMM"); 
				break;

				// %c	Date and time representation	Sun Aug 19 02:56:02 2012
				case 'c': ret.append("EE MMM dd HH:mm:ss yyyy"); 
				break;				
				// %d	Day of the month (01-31)	19
				case 'd': ret.append("dd"); 
				break;

				// %H	Hour in 24h format (00-23)	14
				case 'H': ret.append("HH"); 
				break;

				// %I	Hour in 12h format (01-12)	05
				case 'I': ret.append("hh"); 
				break;

				// %j	Day of the year (001-366)	231
				case 'j': ret.append("DDD"); 
				break;

				// %m	Month as a decimal number (01-12)	08
				case 'm': ret.append("MM"); 
				break;

				// %M	Minute (00-59)	55
				case 'M': ret.append("mm"); 
				break;

				// %p	AM or PM designation	PM
				case 'p': ret.append("a"); 
				break;

				// %S	Second (00-61)	02
				case 'S': ret.append("ss"); 
				break;

				// %U	Week number with the first Sunday as the first day of week one (00-53)	33
				case 'U': ret.append("www"); 
				break;

				// %w	Weekday as a decimal number with Sunday as 0 (0-6)	4
				case 'w': ret.append("uu"); 
				break;

				// %W	Week number with the first Monday as the first day of week one (00-53)	34
				case 'W': ret.append("www"); 
				break;

				// %x	Date representation	08/19/12
				case 'x': ret.append("MM/dd/yy"); 
				break;

				// %X	Time representation	02:50:06
				case 'X': ret.append("HH:mm:ss"); 
				break;

				// %y	Year, last two digits (00-99)	01
				case 'y': ret.append("yy"); 
				break;

				// %Y	Year	2012
				case 'Y': ret.append("yyyy"); 
				break;

				// %Z	Timezone name or abbreviation	CDT
				case 'Z': ret.append("z"); 
				break;

				// %%	A % sign	%
				case '%': ret.append("%"); 
				break;

				default:
					// not supported: keep it as text
					ret.append("'%"+c+"'");
				}
			} else {
				ret.append(c);
			}
		}

		return ret.toString();
	}

	private static boolean isOctal(char c) {
		return c >= '0' && c <= '7';
	}

	private static volatile String localHostName;

	/**
	 * The host name is looked up once: the lookup can take seconds when the name doesn't resolve,
	 * and the prompt is drawn for every command.
	 */
	private static String getLocalHostName() {
		String ret = localHostName;
		if( ret == null ) {
			try {
				ret = InetAddress.getLocalHost().getHostName();
			} catch (UnknownHostException e) {
				ret = "localhost";
			}
			localHostName = ret;
		}
		return ret;
	}

	/** a prompt string's backslash escapes (\\u, \\w, \\$ ...), as bash expands them */
	public String expandPrompt(String val,Date date) {
		return promptEscapes(val, date == null ? new Date() : date, false);
	}

	/**
	 * A prompt string as bash expands it (PS0, PS1, PS2, PS3, ${x@P}): the backslash escapes,
	 * then parameter, command and arithmetic expansion (what the escapes give is not expanded).
	 */
	public String expandPrompt(ShellContext sc, String val) {
		if( !Boolean.TRUE.equals(shellOptions.get("promptvars"))) {
			return promptEscapes(val, new Date(), false);
		}
		String escaped = promptEscapes(val, new Date(), true);
		try {
			return us.bringardner.fsh.exec.Executor.expandWord(sc, escaped);
		} catch (RuntimeException e) {
			return promptEscapes(val, new Date(), false);
		}
	}

	/**
	 * Before each primary prompt: PROMPT_COMMAND's commands (each element of it, if it is an
	 * array), as bash runs them; $? stays the last command's.
	 */
	private void runPromptCommand() {
		Object pc = new ShellContext(this).getVariable("PROMPT_COMMAND");
		if( pc == null ) {
			return;
		}
		java.util.List<String> commands = new java.util.ArrayList<>();
		if( pc instanceof java.util.Collection<?> ) {
			for(Object o : ((java.util.Collection<?>) pc)) {
				commands.add(String.valueOf(o));
			}
		} else if( pc instanceof java.util.Map<?,?> ) {
			for(Object o : ((java.util.Map<?,?>) pc).values()) {
				commands.add(String.valueOf(o));
			}
		} else {
			commands.add(pc.toString());
		}
		int status = status();
		for(String c : commands) {
			if( !c.isBlank()) {
				executeQuietly(c);
				setLastExitCode(status);
			}
		}
	}

	/** the number of the command typed next (\\#) */
	private int commandNumber = 1;

	private String promptEscapes(String val, Date date, boolean quote) {
		StringBuilder ret = new StringBuilder();

		char [] chars = val.toCharArray();

		for (int idx = 0; idx < chars.length; idx++) {
			char c = chars[idx];
			if( c == '\\') {
				if( idx == chars.length-1) {
					ret.append(c);
					continue;
				}

				char next = chars[++idx];
				int mark = ret.length();

				switch (next) {

				// \a 	A bell character.
				case 'a':
					ret.append(((char)7));
					break;
					// \d 	The date, in "Weekday Month Date" format (e.g., "Tue May 26").
				case 'd': 
					ret.append(new SimpleDateFormat("EE MMM dd").format(date));
					break;
					// \D{format} The format is passed to strftime(3) and the result is inserted into the prompt string; an empty format results in a locale-specific time representation. The braces are required.
				case 'D': 
					if( idx+1 < chars.length && chars[idx+1] == '{') {
						idx++;
						StringBuilder tmp = new StringBuilder();
						for(idx++; idx < chars.length && chars[idx] != '}';idx++) {
							tmp.append(chars[idx]);
						}
						// an empty format is the locale's time (%X)
						String fmt = strftimeToJava(tmp.length() == 0 ? "%X" : tmp.toString());
						SimpleDateFormat df = new SimpleDateFormat(fmt);
						ret.append(df.format(date));
					} else {
						// the braces are required
						ret.append("\\D");
					}
					break;

					// \e 	An escape character.
				case 'e': ret.append((char)27); break;

				// \h 	The host name, up to the first ‘.’.
				case 'h': {
					String host = hosted != null ? "fsh" : getLocalHostName();
					int dot = host.indexOf('.');
					ret.append(dot > 0 ? host.substring(0, dot) : host);
				}

					break;
					// \H 	The host name.
				case 'H': 
					try {
						String host = hosted != null ? "fsh" : getLocalHostName();
						FileSource cwd = getCurrentDirectory();
						if (!us.bringardner.parley.files.tree.LocalFiles.isLocal(cwd)) {
							Properties prop = cwd.getFileSourceFactory().getConnectProperties();
							String tmp = prop.getProperty("Host");
							if( tmp == null ) {
								tmp = prop.getProperty("host");
							}
							if( tmp != null) {
								host = tmp;
							}							
						}
						ret.append(host);
					} catch (IOException e) {
						// TODO Auto-generated catch block
						e.printStackTrace();
					} 
					break;
					// \j	The number of jobs currently managed by the shell.
				case 'j':
					ret.append(""+jobManager.getJobs().size());
					break;
					// \l	The base name of the shell’s terminal device name (e.g., "ttys0").
				case 'l':ret.append(NativeKeyboard.ttyName()); 
				break;
				// \n	A newline.
				case 'n': ret.append("\n"); 
				break;
				// \r 	A carriage return.
				case 'r': ret.append("\r");
				break;
				// \s	The name of the shell: the base name of $0 (the portion following the final slash).
				case 's': {
					// (how the shell was called, not a script's $0, as bash's shell_name)
					String zero = System.getProperty("parley.fsh.argv0", "fsh");
					ret.append(zero.substring(zero.lastIndexOf('/')+1).replaceFirst("^-", ""));
					break;
				}

					// \t	The time, in 24-hour HH:MM:SS format.
				case 't':
					SimpleDateFormat tfmt1 = new SimpleDateFormat("HH:mm:ss");
					ret.append(tfmt1.format(date));
					break;
					// \T	The time, in 12-hour HH:MM:SS format.
				case 'T': 
					SimpleDateFormat tfmt2 = new SimpleDateFormat("hh:mm:ss");
					ret.append(tfmt2.format(date)); 
					break;
					// \@ 	The time, in 12-hour am/pm format.
				case '@':
					SimpleDateFormat tfmt3 = new SimpleDateFormat("hh:mm:ss a");
					ret.append(tfmt3.format(date));
					break;
					// \A	The time, in 24-hour HH:MM format.
				case 'A':
					SimpleDateFormat tfmt4 = new SimpleDateFormat("HH:mm");
					ret.append(tfmt4.format(date));
					break;
					// \\u	The username of the current user.
				case 'u':
					// (a hosted shell's user is the one who logged in: not the account the server runs as)
					ret.append(hosted != null ? String.valueOf(envGet("USER")) : System.getProperty("user.name"));
					break;
					// \v	The Bash version (e.g., 2.00).
				case 'v': 
					ret.append(Console.VERSION);
					break;
					// \V	The Bash release, version + patchlevel (e.g., 2.00.0).
				case 'V': 
					ret.append(Console.VERSION);
					break;

					// \w	The value of the PWD shell variable ($PWD), with $HOME abbreviated with a tilde (uses the $PROMPT_DIRTRIM variable).
					// \W	The basename of $PWD, with $HOME abbreviated with a tilde.
				case 'w':
				case 'W': {
					ShellContext vars = new ShellContext(this);
					String pwd = ""+vars.getVariable(VARIABLE_PWD);
					Object homeVar = vars.getVariable("HOME");
					String home = homeVar == null ? "" : homeVar.toString();
					if( next == 'W' ) {
						// its last part; ~ for HOME itself
						if( !home.isEmpty() && pwd.equals(home)) {
							ret.append("~");
						} else if( pwd.equals("/")) {
							ret.append("/");
						} else {
							ret.append(pwd.substring(pwd.lastIndexOf('/')+1));
						}
					} else {
						ret.append(dirTrim(abbreviateHome(pwd, home), vars.getVariable("PROMPT_DIRTRIM")));
					}
				}

					break;

					// \!	The history number of this command.
				case '!':
					ret.append(""+(history.size()+1));
					break;
					// \#	The command number of this command.
				case '#':
					ret.append(""+commandNumber);
					break;
					// \$ If the effective uid is 0, #, otherwise $.
				case '$':
					ret.append("root".equals(System.getProperty("user.name")) ? "#" : "$");
					break;
					// \nnn	The character whose ASCII code is the octal value nnn.
					// \\ A backslash.
				case '\\':
					ret.append("\\");
					break;

					// \[Begin a sequence of non-printing characters. This could be used to embed a terminal control sequence into the prompt.
					// \]End a sequence of non-printing characters.

				case '[':
				case ']':
					// they only mark where the terminal shows nothing (${x@P} with line editing on
					// keeps readline's markers, \001 and \002, as bash's)
					if( PROMPT_MARKERS.get()) {
						ret.append(next == '[' ? (char) 1 : (char) 2);
					}
					break;

				default:
					if(isOctal(next) && idx+2 < chars.length && isOctal(chars[idx+1]) && isOctal(chars[idx+2])) {
						String tmp = ""+chars[idx]+chars[++idx]+chars[++idx];
						ret.append((char)Integer.parseInt(tmp, 8));
					} else {
						// unknown escape: show it as typed, like bash
						ret.append('\\').append(next);
					}
				}

				if( quote ) {
					// what an escape gives is not expanded afterward
					String piece = ret.substring(mark);
					ret.setLength(mark);
					for(char ch : piece.toCharArray()) {
						if( ch == '\\' || ch == '$' || ch == '`' || ch == '"' ) {
							ret.append('\\');
						}
						ret.append(ch);
					}
				}
			} else if( c == '!' && isOptionEnabled(Option.Posix)) {
				// posix mode: ! is the history number, !! a !
				if( idx+1 < chars.length && chars[idx+1] == '!' ) {
					ret.append('!');
					idx++;
				} else {
					ret.append(""+(history.size()+1));
				}
			} else {
				ret.append(c);
			}
		}

		return ret.toString();
	}

	/** expanding ${x@P}: \[ and \] give readline's markers when line editing is on */
	private static final ThreadLocal<Boolean> PROMPT_MARKERS = ThreadLocal.withInitial(() -> false);

	/** ${x@P}: as a prompt, with readline's \001 and \002 for \[ \] when line editing is on (bash's) */
	public String expandPromptTransform(ShellContext sc, String val) {
		boolean was = PROMPT_MARKERS.get();
		PROMPT_MARKERS.set(isOptionEnabled(Option.Emacs) || isOptionEnabled(Option.Vi));
		try {
			return expandPrompt(sc, val);
		} finally {
			PROMPT_MARKERS.set(was);
		}
	}

	/** PROMPT_DIRTRIM=n: \\w keeps the last n directories, after ... */
	private static String dirTrim(String path, Object trim) {
		int n;
		try {
			n = trim == null ? 0 : Integer.parseInt(trim.toString().trim());
		} catch (NumberFormatException e) {
			n = 0;
		}
		if( n <= 0 ) {
			return path;
		}
		String head = path.startsWith("~") ? "~/" : "";
		String rest = path.substring(head.length() == 0 ? 0 : 1);
		String [] parts = rest.split("/");
		java.util.List<String> dirs = new java.util.ArrayList<>();
		for(String part : parts) {
			if( !part.isEmpty()) {
				dirs.add(part);
			}
		}
		if( dirs.size() <= n ) {
			return path;
		}
		return head+".../"+String.join("/", dirs.subList(dirs.size()-n, dirs.size()));
	}

	/** the job with process id id, or else the job numbered id */
	public IJob findJob(int id) {
		IJob ret = jobManager.getJobByPid(id);
		return ret != null ? ret : jobManager.getJob(id);
	}


	KeyboardReader keyboardReader;

	/** the terminal a full-screen command runs on when the keyboard brings its own (a remote or web session), else null */
	public us.bringardner.parley.term.tty.Terminal getTerminal() {
		KeyboardReader kb = keyboardReader;
		return kb == null ? null : kb.getTerminal();
	}

	/**
	 * Use this keyboard instead of the one Console picks itself (a Swing window, or the
	 * native terminal when headless), e.g. a remote terminal such as an SSH session. Set it
	 * before the console starts reading.
	 */
	public void setKeyboardReader(KeyboardReader reader) {
		this.keyboardReader = reader;
	}

	public KeyboardReader getKeyboadReader(boolean setVisible) {
		if( keyboardReader==null ) {
			synchronized (this) {
				if( keyboardReader==null ) {
					if( !GraphicsEnvironment.isHeadless()) {
						// fsh opens a window of its own: give it the look of the other Parley
						// applications. Only here, so a shell in a terminal never loads Swing for it.
						if( !GradientLook.isInstalled()) {
							GradientLook.install();
						}
						ConsoleFrame ret = new ConsoleFrame(this);
						if( exitJvm ) {
							ret.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
						} else {
							// embedded in another program (the viewer): closing the window ends this shell, not the JVM
							ret.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
							ret.addWindowListener(new java.awt.event.WindowAdapter() {
								@Override
								public void windowClosed(java.awt.event.WindowEvent e) {
									if( isRunning() ) {
										stop();
									}
								}
							});
						}
						if( setVisible) {
							try {
								if( SwingUtilities.isEventDispatchThread()) {
									ret.setLocationRelativeTo(null);			
									ret.setVisible(true);											
								} else SwingUtilities.invokeAndWait(()->{
									ret.setLocationRelativeTo(null);			
									ret.setVisible(true);			
								});
							} catch (InvocationTargetException | InterruptedException e) {
							}	
						}
						keyboardReader = ret;
					} else {
						keyboardReader = new NativeKeyboard();
					}
				}
			}
		}



		return keyboardReader;
	}

	/**
	 * One command as it is typed: PS1, then PS2 for each further line it needs (an if with no fi
	 * yet, an open quote, a here-document, a trailing | or \), each line history-expanded
	 * first (set -H). null at the end of the input; "" if there is nothing to run (a blank
	 * line, a history error, :p).
	 */
	public String readCommand(KeyboardReader kb) throws IOException {
		StringBuilder code = new StringBuilder();
		boolean first = true;
		while( true ) {
			kb.setPrompt(getPrompt(first ? Prompt.Primary : Prompt.Secondary));
			String line = kb.readLine(this);
			if( line == null ) {
				if( first ) {
					return null;
				}
				stdErr.println("fsh: syntax error: unexpected end of file");
				return "";
			}
			if( isOptionEnabled(Option.HistExpand)) {
				List<String> commands = new ArrayList<>();
				for(HistoryEntry e : history) {
					commands.add(e.command);
				}
				HistoryExpansion.Result r = HistoryExpansion.expand(line, commands, historyBase);
				if( r.error != null ) {
					stdErr.println("fsh: "+r.error);
					return "";
				}
				if( r.changed ) {
					// as bash shows it (on standard error)
					stdErr.println(r.line);
				}
				if( r.printOnly ) {
					rememberCommand(r.line);
					return "";
				}
				line = r.line;
			}
			if( code.length() > 0 ) {
				code.append('\n');
			}
			code.append(line);
			if( code.toString().isBlank() || us.bringardner.fsh.syntax.Parser.isComplete(code.toString())) {
				return code.toString();
			}
			first = false;
		}
	}

	/**
	 * A typed command goes into the history, as bash keeps it: HISTCONTROL (ignorespace,
	 * ignoredups, ignoreboth, erasedups) and HISTIGNORE (patterns separated by :) leave some
	 * out; a command of several lines is one entry, its lines joined by ; or a space where that
	 * means the same.
	 */
	public void rememberCommand(String typed) {
		if( typed == null || typed.isBlank()) {
			return;
		}
		String control = String.valueOf(shellOrEnvironment("HISTCONTROL"));
		boolean ignoreSpace = control.contains("ignorespace") || control.contains("ignoreboth");
		boolean ignoreDups = control.contains("ignoredups") || control.contains("ignoreboth");
		if( ignoreSpace && (typed.startsWith(" ") || typed.startsWith("\t"))) {
			return;
		}
		if( CredentialPrompts.holdsPlainSecret(typed)) {
			// a password typed on the command line would be saved in the history file
			if( !warnedPlainSecret ) {
				warnedPlainSecret = true;
				stdErr.println("fsh: not saved in the history: the line holds a password. Name it by reference instead,"
						+" such as password=@keychain:parley/ftp (see: help cred)");
			}
			return;
		}
		// (as typed: its blanks are kept, only a newline at its end goes)
		String entry = historyLine(typed.endsWith("\n") ? typed.substring(0, typed.length()-1) : typed);
		historyLastLineAdded = false;
		Object ignore = shellOrEnvironment("HISTIGNORE");
		if( ignore != null && !ignore.toString().isEmpty()) {
			for(String pattern : ignore.toString().split(":")) {
				if( pattern.equals("&") ? !history.isEmpty() && history.get(history.size()-1).command.equals(entry)
						: !pattern.isEmpty() && GlobPattern.compile(pattern.replace("\\&", "&")).matches(entry)) {
					// (& is the line before)
					return;
				}
			}
		}
		if( ignoreDups && !history.isEmpty() && history.get(history.size()-1).command.equals(entry)) {
			return;
		}
		if( control.contains("erasedups")) {
			history.removeIf(e -> e.command.equals(entry));
		}
		addHistory(entry);
	}

	/** a command of several lines as one history line: ; or a space between them where that means the same */
	static String historyLine(String code) {
		if( code.indexOf('\n') < 0 ) {
			return code;
		}
		String meaning;
		try {
			meaning = us.bringardner.fsh.syntax.AstPrinter.print(us.bringardner.fsh.syntax.Parser.parse(code));
		} catch (RuntimeException e) {
			return code;
		}
		String ret = code;
		int at = ret.indexOf('\n');
		while( at >= 0 ) {
			String joined = null;
			for(String sep : new String[] {"; ", " "}) {
				String candidate = ret.substring(0, at)+sep+ret.substring(at+1);
				try {
					if( meaning.equals(us.bringardner.fsh.syntax.AstPrinter.print(us.bringardner.fsh.syntax.Parser.parse(candidate)))) {
						joined = candidate;
						break;
					}
				} catch (RuntimeException e) {
				}
			}
			if( joined != null ) {
				ret = joined;
				at = ret.indexOf('\n');
			} else {
				at = ret.indexOf('\n', at+1);
			}
		}
		return ret;
	}

	public void addHistory(String code) {
		history.add(new HistoryEntry(code));
		historyLinesThisSession++;
		historyLastLineAdded = true;
		truncateHistory();
	}

	/** the number of the first entry (it grows as HISTSIZE drops the oldest) */
	public int historyBase = 1;

	/** $HISTCMD: the history number of the command running (it is in the history already) */
	public int historyNumber() {
		return Math.max(1, historyBase+history.size()-1);
	}
	/** entries added since the history file was last read or written (history -a writes them) */
	/** the history as it is (see restoreHistory) */
	public Object[] saveHistoryState() {
		return new Object[] {new ArrayList<>(history), historyBase, historyLinesThisSession, historyLinesInFile, historyLastLineAdded};
	}

	/** the history as saveHistoryState had it (a subshell's changes to it are its own, as in bash) */
	@SuppressWarnings("unchecked")
	public void restoreHistoryState(Object[] state) {
		history.clear();
		history.addAll((List<HistoryEntry>) state[0]);
		historyBase = (Integer) state[1];
		historyLinesThisSession = (Integer) state[2];
		historyLinesInFile = (Integer) state[3];
		historyLastLineAdded = (Boolean) state[4];
	}

	public int historyLinesThisSession;
	/** the lines of the history file read (history -n reads those after them) */
	public int historyLinesInFile;
	/** the command line just read went into the history (history -s and -p take it out again) */
	public boolean historyLastLineAdded;

	/** history -s, history -p: the line they were on is not kept */
	public void deleteLastHistory() {
		if( !history.isEmpty()) {
			history.remove(history.size()-1);
			if( historyLinesThisSession > 0 ) {
				historyLinesThisSession--;
			}
		}
	}

	/** HISTSIZE (a shell variable, or the environment's), or -1: no limit */
	private int historySize() {
		Object v = getVariable(VARIABLE_HISTSIZE);
		if( v == null ) {
			v = envGet(VARIABLE_HISTSIZE);
		}
		if( v == null ) {
			return -1;
		}
		try {
			int n = Integer.parseInt(v.toString().trim());
			return n < 0 ? -1 : n;
		} catch (NumberFormatException e) {
			return -1;
		}
	}

	private void truncateHistory() {
		int max = historySize();
		while( max >= 0 && history.size() > max ) {
			history.remove(0);
			historyBase++;
		}
	}

	/** a variable of the shell, or else of its environment (an exported one a parent gave) */
	public Object shellOrEnvironment(String name) {
		Object v = getVariable(name);
		return v != null ? v : envGet(name);
	}

	/** $HISTFILE (a shell variable, or the environment's), or null */
	public String historyFile() {
		Object v = getVariable(VARIABLE_HISTFILE);
		if( v == null ) {
			v = envGet(VARIABLE_HISTFILE);
		}
		return v == null || v.toString().isEmpty() ? null : v.toString();
	}

	/** set -o history in a script: the history file is read (once), as bash does */
	public void loadHistory() {
		String f = historyFile();
		if( f != null ) {
			historyLinesInFile = readHistoryFile(f, 0);
		}
	}

	/**
	 * The lines of a history file from line skip on, added to the history ("#time" lines are the
	 * times of the next ones). @return how many lines the file has
	 */
	public int readHistoryFile(String fileName, int skip) {
		try {
			FileSource file = createFileSource(expandHome(fileName));
			if( !file.exists() || file.isDirectory()) {
				return 0;
			}
			char comment = historyComment();
			String text;
			try(InputStream in = file.getInputStream()) {
				text = us.bringardner.fsh.RawUtf8.toText(us.bringardner.fsh.RawUtf8.readAll(in));
			}
			// as bash's read_history: with time stamps (and HISTTIMEFORMAT set) the lines after
			// one are one command, blank lines in it kept (not those right after the stamp);
			// without, a blank line is no command
			boolean multiline = text.length() > 1 && text.charAt(0) == comment && Character.isDigit(text.charAt(1))
					&& shellOrEnvironment("HISTTIMEFORMAT") != null;
			String [] lines = text.split("\n", -1);
			int n = text.endsWith("\n") ? lines.length-1 : lines.length;
			boolean skipBlanks = !multiline;
			Long stamp = null;
			boolean afterStamp = false;
			int count = 0;
			for (int i = 0; i < n; i++) {
				String line = lines[i].endsWith("\r") ? lines[i].substring(0, lines[i].length()-1) : lines[i];
				if( line.length() > 1 && line.charAt(0) == comment && Character.isDigit(line.charAt(1))) {
					stamp = parseHistoryTime(line.substring(1));
					afterStamp = true;
					skipBlanks = true;
					continue;
				}
				count++;
				if( count <= skip || line.isEmpty() && skipBlanks ) {
					continue;
				}
				skipBlanks = !multiline;
				if( multiline && !afterStamp && !history.isEmpty()) {
					HistoryEntry last = history.get(history.size()-1);
					last.command = last.command+"\n"+line;
				} else {
					history.add(new HistoryEntry(afterStamp && stamp != null ? stamp : System.currentTimeMillis(), true, line));
				}
				afterStamp = false;
			}
			truncateHistory();
			return count;
		} catch (IOException e) {
			logError("read history", e);
			return 0;
		}
	}

	/**
	 * The last count entries (all of them if count is -1) written to a history file, after what is
	 * there (append) or in place of it, with "#time" lines when HISTTIMEFORMAT is set (as bash).
	 */
	public boolean writeHistoryFile(String fileName, int count, boolean append) {
		try {
			FileSource file = createFileSource(expandHome(fileName));
			boolean times = getVariable(VARIABLE_HISTTIMEFORMAT) != null;
			char comment = historyComment();
			int from = count < 0 ? 0 : Math.max(0, history.size()-count);
			try(OutputStream out = file.getOutputStream(append)) {
				for (int i = from; i < history.size(); i++) {
					HistoryEntry e = history.get(i);
					if( times ) {
						out.write((""+comment+(e.time/1000)+"\n").getBytes());
					}
					out.write(us.bringardner.fsh.RawUtf8.toBytes(e.command+"\n"));
				}
			}
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	private char historyComment() {
		Object chars = getVariable(VARIABLE_HISTCHARS);
		return chars != null && chars.toString().length() > 2 ? chars.toString().charAt(2) : '#';
	}

	/**
	 * Read history... any errors are ignored.
	 */
	public void readHistory() {
		String fileName = historyFile();
		if( fileName == null ) {
			// (as bash: no HISTFILE, no history file)
			return;
		}
		readHistory(fileName);
	}

	/**
	 * Read history... any errors are ignored.
	 */
	public void readHistory(String fileName) {
		try {
			FileSource file = createFileSource(expandHome(fileName));
			if( file.exists()) {
				char hist_comment = '#';
				Object xxx = getVariable(VARIABLE_HISTCHARS);
				if( xxx !=null) {
					String tmp = xxx.toString();
					if( tmp.length()>2) {
						hist_comment = tmp.charAt(2);
					}
				}

				try(InputStream in = file.getInputStream()) {
					long loadTime = System.currentTimeMillis();
					List<HistoryEntry> tmp = new ArrayList<>();
					String [] lines = us.bringardner.fsh.RawUtf8.toText(us.bringardner.fsh.RawUtf8.readAll(in)).split("\n");
					for (int lineNum = 0; lineNum < lines.length; lineNum++) {
						String line = lines[lineNum].trim();						
						if( line.isEmpty()) {
							continue;
						}
						long time = loadTime;
						if( line.charAt(0) == hist_comment) {
							// "#<time>" is the time of the command on the next line; other comments are skipped
							Long stamp = parseHistoryTime(line.substring(1));
							if( stamp == null || lineNum+1 >= lines.length) {
								continue;
							}
							String next = lines[lineNum+1].trim();
							if( next.isEmpty() || next.charAt(0) == hist_comment) {
								continue;
							}
							time = stamp;
							line = next;
							lineNum++;
						}
						tmp.add(new HistoryEntry(time, true, line));
					}
					history = tmp;
				}
			}
			truncateHistory();
		} catch (IOException e) {
			logError("read history", e);
		}
	}

	private static Long parseHistoryTime(String text) {
		try {
			long t = Long.parseLong(text.trim());
			// (bash's are seconds; fsh wrote milliseconds once)
			return t < 100_000_000_000L ? t*1000 : t;
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/**
	 * @return fileName with a leading ~ replaced by $HOME
	 */
	private String expandHome(String fileName) {
		if( fileName.equals("~") || fileName.startsWith("~/") || fileName.startsWith("~\\")) {
			Object home = envGet("HOME");
			if( home == null ) {
				home = System.getProperty("user.home");
			}
			return home+fileName.substring(1);
		}
		return fileName;
	}

	/**
	 * Save history ... any errors are ignored
	 */
	public void saveHistory() {
		String fileName = historyFile();
		if( fileName == null ) {
			// (as bash: no HISTFILE, no history file)
			return;
		}
		saveHistory(fileName);
	}

	/**
	 * Save history ... any errors are ignored
	 */
	public void saveHistory(String fileName) {
		try {
			truncateHistory();
			FileSource file = createFileSource(expandHome(fileName));

			// the in-memory history includes what was read at startup, so replace the file
			try(OutputStream out = file.getOutputStream(false)) {
				char hist_comment = '#';
				Object xxx = getVariable(VARIABLE_HISTCHARS);
				if( xxx !=null) {
					String tmp = xxx.toString();
					if( tmp.length()>2) {
						hist_comment = tmp.charAt(2);
					}
				}

				// as bash's: time stamps (in seconds) only with HISTTIMEFORMAT set, and only the last
				// $HISTFILESIZE commands
				boolean stamps = shellOrEnvironment("HISTTIMEFORMAT") != null;
				int from = 0;
				Object size = shellOrEnvironment("HISTFILESIZE");
				if( size != null && size.toString().matches("[0-9]+")) {
					long keep = Long.parseLong(size.toString());
					from = (int) Math.max(0, history.size()-Math.min(keep, Integer.MAX_VALUE));
				}
				for(HistoryEntry e : history.subList(from, history.size())) {
					if( stamps ) {
						out.write((""+hist_comment+(e.time/1000)+"\n").getBytes());
					}
					out.write(us.bringardner.fsh.RawUtf8.toBytes(e.command+"\n"));
				}
			}

		} catch (IOException e) {
			logError("save history", e);
		}

	}













	public static String [] splitForArgs(String line) {
		List<String> ret = new ArrayList<>();
		byte data [] = line.getBytes();
		StringBuilder buf = new StringBuilder();
		boolean inQuote = false;
		for (int idx = 0; idx < data.length; idx++) {
			char c = (char)data[idx];
			if( c == '"') {
				inQuote = !inQuote;
			} else {
				if( inQuote || !Character.isWhitespace(c)) {
					buf.append(c);
				} else {
					if( buf.length() > 0) {
						ret.add(buf.toString());
						buf.setLength(0);	
					}
				}
			}
		}
		if( buf.length() > 0) {
			ret.add(buf.toString());
		}

		return ret.toArray(new String[ret.size()]);
	}




	public static String getDefaultPath() {
		return defaultPath;
	}

	public static void setDefaultPath(String path) {
		defaultPath = path;
	}



	public InputStream getInputStream(String path) throws IOException {
		FileSource file = tree.createFileSource(path);
		return file.getInputStream();
	}

	boolean isHidden(FileSource file) throws IOException {
		return file.isHidden() || file.getName().startsWith(".");
	}

	public OutputStream getOutputStream(String path, boolean append) throws IOException {
		FileSource file = tree.createFileSource(path);
		return file.getOutputStream(append);
	}


	public String readCode(InputStream stdin) throws IOException {
		StringBuffer ret = new StringBuffer();
		boolean done = false;
		int i = stdin.read();
		boolean escape=false;
		if( !eof) {
			while(i>=0 && !done) {
				char c = (char)i;
				if( c =='\\') {
					// escape next char
					escape = true;
				} else {
					if(escape) {
						ret.append(c);
						escape = false;
					} else {
						if( c == '\n') {
							done = true;
						} else {
							ret.append(c);
						}
					}
				}
				if( !done) {
					i = stdin.read();
				}
			}
			if( i == -1) {
				eof = true;
			}
		}
		return ret.toString();
	}

	public Map<String, Object> getVariables() {
		return Collections.unmodifiableMap(variables);
	}

	public Object getVariable(String name) {
		return variables.get(name);
	}



	/**
	 * Listeners are called on this thread, one event at a time and in order.
	 */
	private static final ExecutorService propertyEvents = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Console property events");
		t.setDaemon(true);
		return t;
	});

	public void setVariable(String name, Object value) {
		// a null value unsets the variable (the map does not hold nulls)
		Object old = value == null ? variables.remove(name) : variables.put(name, value);		
		List<PropertyChangeListener> tmp = listners.get(name);
		if( tmp !=null) {
			PropertyChangeEvent event = new PropertyChangeEvent(Console.this, name, old, value);
			propertyEvents.execute(()->{
				for(PropertyChangeListener l : tmp) {
					l.propertyChange(event);
				}
			});
		}
	}



	/**
	 * What a subshell may change: variables, the environment, positional parameters, options,
	 * aliases, functions, the current directory and file descriptors above 2. ( ... ) and $( )
	 * take one before they run and restore it after, so their changes do not reach the shell, as
	 * in bash. ($? is not part of it: the subshell's status is the status of ( ... ).)
	 */
	public static final class Snapshot {
		private final Map<String,Object> variables;
		private final Map<String,Object> environment;
		private final List<Object> positional;
		private final List<Option> options;
		private final Map<String,Boolean> shellOptions;
		private final Map<String,Object> alias;
		private final Map<String,ShellFunction> functions;
		private final FileSource cwd;
		private final Map<Integer,FileDiscriptor> files;
		private final List<String> processSettings;
		private final List<String> dirStack;
		private final Integer umask;
		private final int openFilesLimit;
		private final String lastArgument;
		private final Map<String,Object []> hashTable;
		/** attributes: a subshell's readonly, -i, -l/-u and readonly functions are its own */
		private final java.util.Set<String> readonly, integer, readonlyFunctions, declaredUnset, pendingExports;
		private final Map<String,Character> cases;
		/** a subshell's traps are its own */
		private final Map<ConsoleMetaSignal,List<String>> traps;
		private final Map<Integer,List<ConsoleSignalHandler>> osTraps;

		private Snapshot(Console c) throws IOException {
			traps = new java.util.HashMap<>(c.metaTraps());
			osTraps = new java.util.HashMap<>(c.osSignalHandlers);
			readonly = new java.util.HashSet<>(c.readonlyVariables);
			integer = new java.util.HashSet<>(c.integerVariables);
			readonlyFunctions = new java.util.HashSet<>(c.readonlyFunctions);
			declaredUnset = new java.util.HashSet<>(c.declaredUnset);
			pendingExports = new java.util.HashSet<>(c.pendingExports);
			cases = new java.util.HashMap<>(c.caseVariables);
			processSettings = new ArrayList<>(c.processSettings);
			dirStack = new ArrayList<>(c.dirStack);
			umask = c.umask;
			openFilesLimit = c.openFilesLimit;
			lastArgument = c.lastArgument;
			hashTable = new java.util.LinkedHashMap<>(c.hashTable);
			// arrays by value: a subshell's a[1]=x or m[k]=v changes the arrays it shares with
			// the shell, and restore puts these copies back
			variables = new TreeMap<>();
			for(Map.Entry<String,Object> e : c.variables.entrySet()) {
				variables.put(e.getKey(), ShellContext.copyValue(e.getValue()));
			}
			environment = new TreeMap<>(c.environmentVariables);
			positional = new ArrayList<>(c.positionalParameters);
			options = new ArrayList<>(c.optionList());
			shellOptions = new TreeMap<>(c.getShellOptions());
			alias = new TreeMap<>(c.alias);
			functions = new TreeMap<>(c.functions);
			cwd = c.getCurrentDirectory();
			files = new java.util.concurrent.ConcurrentSkipListMap<>(c.getFiles());
		}
	}

	public Snapshot snapshot() throws IOException {
		return new Snapshot(this);
	}

	public void restore(Snapshot s) throws IOException {
		Map<ConsoleMetaSignal,List<String>> meta = metaTraps();
		meta.clear();
		meta.putAll(s.traps);
		osSignalHandlers.clear();
		osSignalHandlers.putAll(s.osTraps);
		// (umask, ulimit and hash in a subshell are its own)
		processSettings.clear();
		processSettings.addAll(s.processSettings);
		readonlyVariables.clear();
		readonlyVariables.addAll(s.readonly);
		integerVariables.clear();
		integerVariables.addAll(s.integer);
		readonlyFunctions.clear();
		readonlyFunctions.addAll(s.readonlyFunctions);
		declaredUnset.clear();
		declaredUnset.addAll(s.declaredUnset);
		pendingExports.clear();
		pendingExports.addAll(s.pendingExports);
		caseVariables.clear();
		caseVariables.putAll(s.cases);
		dirStack.clear();
		dirStack.addAll(s.dirStack);
		umask = s.umask;
		openFilesLimit = s.openFilesLimit;
		// ($_ of a subshell is its own)
		lastArgument = s.lastArgument;
		hashTable.clear();
		// (in reverse: each goes back to the head of its bucket, so the order is bash's again)
		List<Map.Entry<String,Object[]>> back = new ArrayList<>(s.hashTable.entrySet());
		java.util.Collections.reverse(back);
		for(Map.Entry<String,Object[]> e : back) {
			hashTable.put(e.getKey(), e.getValue());
		}
		variables.clear();
		variables.putAll(s.variables);
		environmentVariables.clear();
		environmentVariables.putAll(s.environment);
		positionalParameters.clear();
		positionalParameters.addAll(s.positional);
		optionList().clear();
		optionList().addAll(s.options);
		getShellOptions().clear();
		getShellOptions().putAll(s.shellOptions);
		alias.clear();
		alias.putAll(s.alias);
		functions.clear();
		functions.putAll(s.functions);
		changeDirectory(s.cwd);
		synchronized (this) {
			// close what the subshell opened (exec 3>file) and put back what it closed or replaced
			Map<Integer,FileDiscriptor> files = getFiles();
			for(Integer id : new ArrayList<>(files.keySet())) {
				if( id > 2 && files.get(id) != s.files.get(id)) {
					closeFileDistcriptor(id);
				}
			}
			for(Map.Entry<Integer,FileDiscriptor> e : s.files.entrySet()) {
				if( e.getKey() > 2 ) {
					files.put(e.getKey(), e.getValue());
				}
			}
		}
	}

	/**
	 * A pipe stage's own current directory and options: the stage runs on its own thread, at the
	 * same time as the shell, so cd, set -x and shopt there must not change the shell's (bash's
	 * stages are subshells). Threads a stage starts inherit it.
	 */
	public static final class StageState {
		/** the stage's own $?: it starts as the shell's was, as after bash's fork */
		int lastExitCode;
		FileSource cwd;
		List<Option> options;
		Map<String,Boolean> shellOptions;
		/** the stage's own EXIT trap (it does not change the shell's) */
		List<String> exitTrap;
		boolean ownExitTrap;
		/** the stage's own signal traps (trap in a job or a pipe stage does not change the shell's) */
		Map<Integer,List<ConsoleSignalHandler>> osTraps;
		/** and its own DEBUG, ERR and RETURN traps, as they were when it started (one the shell sets
		 * later is not its: bats starts its timeout's subshell before it sets its DEBUG trap) */
		Map<ConsoleMetaSignal,List<String>> metaTraps;
		/** the stage's own descriptors (exec 3>&- in a pipe stage does not close the shell's 3) */
		Map<Integer,FileDiscriptor> files;
		/** the descriptors it was started with: closing one there leaves the stream open for the shell */
		java.util.Set<FileDiscriptor> inheritedFds;
	}

	private final InheritableThreadLocal<StageState> stage = new InheritableThreadLocal<>();

	/**
	 * This thread is a pipe stage: from now on it has its own copy of the directory and options.
	 */
	public void enterStage() throws IOException {
		StageState s = new StageState();
		s.lastExitCode = status();
		s.cwd = getCurrentDirectory();
		s.options = new OptionList(optionList());
		s.shellOptions = new ConcurrentHashMap<>(getShellOptions());
		s.osTraps = new ConcurrentSkipListMap<>(osTraps());
		s.metaTraps = new ConcurrentSkipListMap<>(metaTraps());
		// (the shell's table changes as stages start: a copy that may be made as it does)
		s.files = new java.util.concurrent.ConcurrentSkipListMap<>(getFiles());
		s.inheritedFds = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		s.inheritedFds.addAll(s.files.values());
		stage.set(s);
	}

	/** the DEBUG, ERR and RETURN traps on this thread: a stage's own, or the shell's (EXIT is the shell's) */
	private Map<ConsoleMetaSignal,List<String>> metaTraps() {
		StageState s = stage.get();
		return s != null && s.metaTraps != null ? s.metaTraps : signalHandlers;
	}

	/** the signal traps on this thread: a stage's own, or the shell's */
	private Map<Integer,List<ConsoleSignalHandler>> osTraps() {
		StageState s = stage.get();
		return s != null && s.osTraps != null ? s.osTraps : osSignalHandlers;
	}

	/** the signal traps this thread has now (a stage's own, or the shell's): see trapsFor */
	public Map<Integer,List<ConsoleSignalHandler>> currentOsTraps() {
		return osTraps();
	}

	/**
	 * The signals a program ctx starts ignores, as bash's inherit SIG_IGN: those ignored when the
	 * shell started and those trapped with ''.
	 */
	public java.util.Set<Integer> ignoredSignals(ShellContext ctx) {
		java.util.Set<Integer> ret = new java.util.TreeSet<>(SignalState.IGNORED_AT_START);
		ret.addAll(ignoredAtStart);
		for(Map.Entry<Integer,List<ConsoleSignalHandler>> e : trapsFor(ctx).entrySet()) {
			List<ConsoleSignalHandler> h = e.getValue();
			if( !h.isEmpty() && h.get(h.size()-1).action.isEmpty()) {
				ret.add(e.getKey());
			}
		}
		return ret;
	}

	/** the signal traps ctx has (from another thread: a signal for its subshell) */
	public Map<Integer,List<ConsoleSignalHandler>> trapsFor(ShellContext ctx) {
		return ctx.stageTraps != null ? ctx.stageTraps : osSignalHandlers;
	}

	/** the options in effect on this thread (a stage's own, or the shell's) */
	private List<Option> optionList() {
		StageState s = stage.get();
		return s != null ? s.options : options;
	}

	/** the options set now (set -e ... , $-) */
	public List<Option> getOptions() {
		return Collections.unmodifiableList(new ArrayList<>(optionList()));
	}

	public FileSource getCurrentDirectory() throws IOException {
		FileSource dir = shellDirectory();
		// (for a sudo command the same folder, reached the way its files are: ls with no name lists it)
		return isElevated() ? elevatedTree().createFileSource(dir.getAbsolutePath().replace('\\', '/')) : dir;
	}

	/** the shell's (or the pipe stage's) directory, as the person's */
	private FileSource shellDirectory() throws IOException {
		StageState s = stage.get();
		return s != null ? s.cwd : tree.getCurrentDirectory();
	}

	/** set the directory without PWD and OLDPWD (a stage's, or the shell's) */
	public void changeDirectory(FileSource dir) throws IOException {
		StageState s = stage.get();
		if( s != null ) {
			s.cwd = dir;
		} else {
			tree.setCurrentDirectory(dir);
		}
	}



	public char getSeparatorChar() {
		return tree.getSeparatorChar();
	}



	public FileSource[] listRoots() throws IOException {		
		return tree.listRoots();
	}



	public FileSource createFileSource(String path) throws IOException {
		if( isElevated()) {
			return createElevatedFileSource(path);
		}
		if(path.equals(".")) {
			return getCurrentDirectory();
		}
		if( path.equals("..")) {
			// (the tree's parent: from a connection's folder, the folder it is connected in)
			FileSource cwd = getCurrentDirectory();
			String parent = VirtualFileSourceFactory.parentPath(cwd.getAbsolutePath().replace('\\', '/'));
			return parent == null || !parent.startsWith("/") || cwd.getAbsolutePath().indexOf('\\') >= 0
					? cwd.getParentFile() : tree.createFileSource(parent);
		}
		StageState s = stage.get();
		if( s != null && !path.isEmpty() && !path.startsWith("/") && !path.startsWith("~") && !(path.length() > 1 && path.charAt(1) == ':')) {
			// relative to the stage's own directory
			String dir = s.cwd.getAbsolutePath();
			return tree.createFileSource(dir.endsWith("/") ? dir+path : dir+"/"+path);
		}
		return tree.createFileSource(path);
	}



	// ---- sudo: the files a command reaches through connections that allow it (SftpFileSourceFactory elevate) ----

	/** set (for this thread and the threads it starts) while a sudo command runs */
	private final InheritableThreadLocal<Boolean> elevation = new InheritableThreadLocal<>();
	private VirtualFileSourceFactory elevatedTree;
	private Map<String, FileSource> elevatedTreeFor;

	/** a sudo command is running in this thread (or the one that started it) */
	public boolean isElevated() {
		return Boolean.TRUE.equals(elevation.get());
	}

	/** what a command run by sudo is: the code, with this thread (and what it starts) reaching files as the connections allow */
	public interface Elevated {
		int run() throws IOException;
	}

	/** Runs body with the files of connections that allow it reached through their elevated connection. */
	public int runElevated(Elevated body) throws IOException {
		Boolean before = elevation.get();
		elevation.set(Boolean.TRUE);
		try {
			return body.run();
		} finally {
			if( before == null ) {
				elevation.remove();
			} else {
				elevation.set(before);
			}
		}
	}

	/** the connections that allow sudo: where each is connected, and the factory */
	private Map<String, ElevatableFileSourceFactory> elevatableConnections() throws IOException {
		Map<String, ElevatableFileSourceFactory> ret = new java.util.TreeMap<>();
		for(Map.Entry<String, FileSource> e : tree.connections().entrySet()) {
			FileSourceFactory f = e.getValue().getFileSourceFactory();
			if( f instanceof ElevatableFileSourceFactory && ((ElevatableFileSourceFactory) f).isElevationAllowed()) {
				ret.put(e.getKey(), (ElevatableFileSourceFactory) f);
			}
		}
		return ret;
	}

	/**
	 * Whether sudo, run on these words, is fsh's: some connection allows it and the current
	 * directory or one of the words is in it. Otherwise it is the system's sudo, as always.
	 */
	public boolean sudoReaches(List<String> words) throws IOException {
		Map<String, ElevatableFileSourceFactory> at = elevatableConnections();
		if( at.isEmpty()) {
			return false;
		}
		String cwd = shellDirectory().getAbsolutePath().replace('\\', '/');
		for(String a : at.keySet()) {
			if( cwd.equals(a) || cwd.startsWith(a+"/")) {
				return true;
			}
		}
		return sudoNames(words) != null;
	}

	/** where the connection that allows sudo is connected, when one of the words names it (a path in it); else null */
	public String sudoNames(List<String> words) throws IOException {
		for(String a : elevatableConnections().keySet()) {
			java.util.regex.Pattern p = java.util.regex.Pattern.compile("(^|[\\s'\"=:<>|;(])"+java.util.regex.Pattern.quote(a)+"(/|$|[\\s'\";)|])");
			for(String w : words) {
				if( p.matcher(w).find()) {
					return a;
				}
			}
		}
		return null;
	}

	/**
	 * Where a connection is connected, when one of the words is a path in it (/mx1/etc/hosts, or an option's
	 * value as --file=/mx1/x) and the system has no such path itself; else null. A program of the local system
	 * can't reach the files there.
	 */
	public String connectionNames(List<String> words) {
		for(String a : tree.connections().keySet()) {
			if( a.equals("/")) {
				continue;
			}
			for(String w : words) {
				int eq = w.startsWith("-") ? w.indexOf('=') : -1;
				String path = eq > 0 ? w.substring(eq+1) : w;
				if( (path.equals(a) || path.startsWith(a+"/")) && !new java.io.File(path).exists()) {
					return a;
				}
			}
		}
		return null;
	}

	/** what is said when a program of the local system is given the files of a connection (status 126) */
	public static String localProgramSaid(String name, String at) {
		return name+" is a program of the local system, so it can't reach "+at
				+(UTILITIES.contains(name) ? " (shopt -s fshutils makes it fsh's own)" : "");
	}

	/**
	 * The tree sudo's commands use: the shell's own, with each connection that allows sudo replaced
	 * by the same folder on its elevated connection. Paths are the shell's (/prod/etc/hosts), so
	 * what commands print and resolve again stays right. Made again when the connections change.
	 */
	private synchronized VirtualFileSourceFactory elevatedTree() throws IOException {
		Map<String, FileSource> now = tree.connections();
		if( elevatedTree != null && sameConnections(now, elevatedTreeFor)) {
			return elevatedTree;
		}
		VirtualFileSourceFactory ret = new VirtualFileSourceFactory();
		List<String> paths = new ArrayList<>(now.keySet());
		paths.sort((a, b) -> a.length() != b.length() ? a.length()-b.length() : a.compareTo(b));
		for(String at : paths) {
			FileSource top = now.get(at);
			FileSourceFactory f = top.getFileSourceFactory();
			FileSource use = top;
			if( f instanceof ElevatableFileSourceFactory && ((ElevatableFileSourceFactory) f).isElevationAllowed()) {
				try {
					use = ((ElevatableFileSourceFactory) f).elevated().createFileSource(top.getAbsolutePath());
				} catch (IOException e) {
					throw new IOException("sudo: "+at+": "+e.getMessage(), e);
				}
			}
			ret.connectAt(at, use);
		}
		elevatedTree = ret;
		elevatedTreeFor = now;
		return ret;
	}

	private static boolean sameConnections(Map<String, FileSource> a, Map<String, FileSource> b) {
		if( b == null || a.size() != b.size()) {
			return false;
		}
		for(Map.Entry<String, FileSource> e : a.entrySet()) {
			if( b.get(e.getKey()) != e.getValue()) {
				return false;
			}
		}
		return true;
	}

	/** createFileSource for a sudo command: relative names are looked up from the current directory's path in the elevated tree */
	private FileSource createElevatedFileSource(String path) throws IOException {
		VirtualFileSourceFactory t = elevatedTree();
		String cwd = shellDirectory().getAbsolutePath().replace('\\', '/');
		String abs = path;
		if( path.equals(".")) {
			abs = cwd;
		} else if( path.equals("..")) {
			String parent = VirtualFileSourceFactory.parentPath(cwd);
			abs = parent == null ? cwd : parent;
		} else if( !path.isEmpty() && !path.startsWith("/") && !path.startsWith("~") && !(path.length() > 1 && path.charAt(1) == ':')) {
			abs = cwd.endsWith("/") ? cwd+path : cwd+"/"+path;
		}
		return t.createFileSource(abs);
	}

	/** change the directory and PWD (cd, pushd and popd set OLDPWD; starting in a directory does not) */
	public void setCurrentDirectory(FileSource dir) throws IOException {
		changeDirectory(dir);
		if( stage.get() == null ) {
			// (in a pipe stage cd sets the stage's PWD)
			setVariable(VARIABLE_PWD, dir.getAbsolutePath());
		}
	}

	public boolean isOptionEnabled(Option o) {
		return optionList().contains(o);
	}


	public void setOption(Option o,boolean enable) {
		if( o == Option.RistrictectShell ) {
			// set -r: restricted for good (set +r is refused by set)
			if( enable ) {
				setRestricted();
			}
			return;
		}
		if( o == Option.Posix && enable ) {
			// as bash: posix mode turns on expand_aliases
			getShellOptions().put("expand_aliases", true);
		}
		if( o == Option.History && enable && !isInteractive && historyLinesThisSession == 0 && !optionList().contains(o)) {
			// set -o history in a script: the history file is read, as bash's
			loadHistory();
		}
		if( o == Option.IgnoreEof ) {
			// as bash: set -o ignoreeof is IGNOREEOF=10
			if( enable ) {
				variables.put("IGNOREEOF", "10");
			} else {
				variables.remove("IGNOREEOF");
			}
		}
		if( (o == Option.Vi || o == Option.Emacs) && enable ) {
			// (one editing mode at a time, as bash's; readline's editing-mode says which)
			optionList().remove(o == Option.Vi ? Option.Emacs : Option.Vi);
			LineEditor.VARIABLES.put("editing-mode", o == Option.Vi ? "vi" : "emacs");
		}
		if( !enable ) {
			optionList().remove(o);
		} else if(!optionList().contains(o)) {
			optionList().add(o);
		}
	}

	/** readline's editing-mode (bind 'set editing-mode vi', ~/.inputrc): the shell's set -o vi or emacs */
	public void applyEditingMode() {
		boolean vi = "vi".equals(LineEditor.VARIABLES.get("editing-mode"));
		if( vi != isOptionEnabled(Option.Vi)) {
			setOption(vi ? Option.Vi : Option.Emacs, true);
		}
	}

	/** an option on or off, without what setOption does besides */
	public void enableOptionQuietly(Option o, boolean enable) {
		if( !enable ) {
			optionList().remove(o);
		} else if( !optionList().contains(o)) {
			optionList().add(o);
		}
	}

	/** the set -o options on now (local - keeps them, to put back) */
	public List<Option> snapshotOptions() {
		return new ArrayList<>(optionList());
	}

	/** set -o options as they were (a function with local - returns) */
	public void restoreOptions(List<Option> saved) {
		for(Option o : Option.values()) {
			boolean want = saved.contains(o);
			if( want != optionList().contains(o)) {
				setOption(o, want);
			}
		}
	}

	/** $SHELLOPTS: the set -o options that are on, by name, : between */
	public String shellOpts() {
		java.util.TreeSet<String> on = new java.util.TreeSet<>();
		for(Option o : optionList()) {
			if( o.longName.length() > 1 && Character.isLowerCase(o.longName.charAt(0)) && o != Option.KeyboardEcho && o != Option.VerboseError ) {
				on.add(o.longName);
			}
		}
		return String.join(":", on);
	}

	/** $BASHOPTS: the shopt options that are on, : between */
	public String bashOpts() {
		java.util.TreeSet<String> on = new java.util.TreeSet<>();
		for(Map.Entry<String, Boolean> e : getShellOptions().entrySet()) {
			if( Boolean.TRUE.equals(e.getValue())) {
				on.add(e.getKey());
			}
		}
		return String.join(":", on);
	}


	/**
	 * Removes the file system connected at at and disconnects its factory (unless another
	 * connection still uses that factory).
	 *
	 * @throws IOException if nothing is connected there, or the disconnect fails
	 */
	public void disconnect(String at) throws IOException {
		String path = at;
		while( path.length() > 1 && path.endsWith("/")) {
			path = path.substring(0, path.length()-1);
		}
		if( path.isEmpty() || path.charAt(0) != '/' && !VirtualFileSourceFactory.isDrivePath(path)) {
			throw new IOException("a connection is at a path such as /sftp (or C:/sftp on Windows): "+at);
		}
		if( path.equals("/")) {
			throw new IOException("/ is the shell's own file system, not a connection");
		}
		FileSource removed = tree.disconnectAt(path);
		if( removed == null ) {
			throw new IOException("nothing is connected at "+path);
		}
		FileSourceFactory factory = removed.getFileSourceFactory();
		if( factory != null && !tree.uses(factory)) {
			factory.disConnect();
		}
	}

	/** how long a shell that is ending waits for its connections to close */
	static final long EXIT_DISCONNECT_MILLIS = 5000;

	/**
	 * Disconnects every connection the shell has, as disconnect does for each, so a remote file system
	 * is closed properly (an sftp session says goodbye, an ftp one QUITs) when the shell ends, instead of
	 * being dropped when the program does. One that won't close doesn't keep the others from closing,
	 * and an unreachable server can't keep the shell from ending: it waits at most waitMillis.
	 */
	public void disconnectAll(long waitMillis) {
		Thread t = new Thread(this::disconnectEach, "fsh disconnect all");
		t.setDaemon(true);
		t.start();
		try {
			t.join(waitMillis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void disconnectEach() {
		if( tree == null ) {
			return;
		}
		Map<String, FileSource> now;
		try {
			now = new TreeMap<>(tree.connections());
		} catch (RuntimeException e) {
			return;
		}
		for(Map.Entry<String, FileSource> e : now.entrySet()) {
			FileSourceFactory f = e.getValue().getFileSourceFactory();
			if( f == null || f == FileSourceFactory.getDefaultFactory()) {
				// (the shell's own file system isn't a connection to close)
				continue;
			}
			try {
				disconnect(e.getKey());
			} catch (IOException | RuntimeException ex) {
				// (the others still close)
			}
		}
	}

	/** what is connected at path, as connect and ls -l describe it (memory, sftp tony@build:/home), or null */
	public String connectionAt(String path) throws IOException {
		FileSource top = tree.connectionAt(path);
		return top == null ? null : describeConnection(top);
	}

	/** a connection as connect and ls -l show it: the file system, and user@host:folder when it has a host */
	public static String describeConnection(FileSource top) {
		FileSourceFactory f = top.getFileSourceFactory();
		java.util.Properties p = f.getConnectProperties();
		String host = p == null ? null : p.getProperty("host");
		String user = p == null ? null : p.getProperty("user");
		String folder = top.getAbsolutePath();
		StringBuilder b = new StringBuilder(f.getTypeId());
		if( host != null && !host.trim().isEmpty()) {
			b.append(' ');
			if( user != null && !user.trim().isEmpty()) {
				b.append(user.trim()).append('@');
			}
			b.append(host.trim()).append(':').append(folder);
		} else if( !folder.equals("/") ) {
			b.append(' ').append(folder);
		}
		return b.toString();
	}

	public Object getEvironmentVariables(String name) {		
		return envGet(name);
	}

	public void setEnvironmentVariable(String name,Object value) {
		if( value == null ) {
			envRemove(name);
		} else {
			envPut(name, value);
		}
	}

	public Map<String, Object> getEnvironmentVariable() {
		return Collections.unmodifiableMap(environmentVariables);
	}


	public String getAdminMessage() {
		return adminMessage;
	}

	public void setAdminMessage(String adminMessage) {
		this.adminMessage = adminMessage;
	}


	/** the traps running on this thread (a pipe stage's runs while the shell's does: each its own) */
	private final ThreadLocal<Stack<ConsoleMetaSignal>> trapsRunning = ThreadLocal.withInitial(Stack::new);


	public void handleMetaSignal(ConsoleMetaSignal signal) {

		if( signal == ConsoleMetaSignal.Exit && (exitTrapRunning || exitTrapRanAt != null && exitTrapRanAt == 0)) {
			// (it ran where the shell exited: not again)
			return;
		}
		if( !trapsRunning.get().contains(signal)) {			
			List<String> actions = signalHandlers.get(signal);
			if( actions !=null) {
				trapsRunning.get().push(signal);
				for(int idx=0, sz=actions.size(); idx < sz; idx++ ) {			
					String code = actions.get(idx);

					try {
						executeScript(code);
					} catch (Exception e) {
						e.printStackTrace();
					}
				}
				trapsRunning.get().pop();
			}
		}
	}

	public void setLastExitCode(int code) {
		status(code);
	}

	/** complete's specs, by command (-D, -E, -I for the default, an empty line, a command's name) */
	/** (complete -p lists them in bash's order: its table has 512 buckets) */
	private final Map<String, Completion.Spec> completions = new BashHashTable<>(512);

	public Map<String, Completion.Spec> getCompletions() {
		return completions;
	}

	/** the spec for command (its path, then its name), else complete -D's, or null */
	public Completion.Spec getCompletion(String command) {
		Completion.Spec ret = completions.get(command);
		if( ret == null && command.contains("/")) {
			ret = completions.get(command.substring(command.lastIndexOf('/')+1));
		}
		return ret != null ? ret : completions.get("-D");
	}

	/** shopt's options, by name */
	private final Map<String,Boolean> shellOptions = new ConcurrentHashMap<>();
	{
		// bash's, with bash's defaults
		for(String n : new String[] {"array_expand_once", "assoc_expand_once", "autocd", "bash_source_fullpath",
				"cdable_vars", "cdspell", "checkhash", "checkjobs", "compat31", "compat32", "compat40", "compat41",
				"compat42", "compat43", "compat44", "direxpand", "dirspell", "dotglob", "execfail", "expand_aliases",
				"extdebug", "extglob", "failglob", "globstar", "gnu_errfmt", "histappend", "histreedit", "histverify",
				"huponexit", "inherit_errexit", "lastpipe", "lithist", "localvar_inherit", "localvar_unset",
				"mailwarn", "no_empty_cmd_completion", "nocaseglob", "nocasematch", "noexpand_translation", "nullglob",
				"progcomp_alias", "restricted_shell", "shift_verbose", "varredir_close", "xpg_echo"}) {
			shellOptions.put(n, false);
		}
		for(String n : new String[] {"checkwinsize", "cmdhist", "complete_fullquote", "extquote", "force_fignore",
				"globasciiranges", "globskipdots", "hostcomplete", "interactive_comments", "patsub_replacement",
				"progcomp", "sourcepath"}) {
			shellOptions.put(n, true);
		}
		// set by how the shell started (-l)
		shellOptions.put("login_shell", false);
		// a prompt's $x, $(cmd) and $((n)) are expanded
		shellOptions.put("promptvars", true);
		// fsh's: all of the UTILITIES are builtins
		shellOptions.put(FSHUTILS, false);
	}

	public Map<String,Boolean> getShellOptions() {
		StageState s = stage.get();
		return s != null ? s.shellOptions : shellOptions;
	}

	/** getopts: OPTIND and where in that word the next letter is */
	private int getoptsIndex = 1;
	private int getoptsPos = 0;

	/** where in the word at optind getopts is (0 if OPTIND was changed by the script) */
	public int getoptsPosition(int optind) {
		return optind == getoptsIndex ? getoptsPos : 0;
	}

	/** {OPTIND, the letter in that word} getopts is at */
	public int[] getoptsState() {
		return new int[] {getoptsIndex, getoptsPos};
	}

	public void setGetoptsPosition(int optind, int pos) {
		getoptsIndex = optind;
		getoptsPos = pos;
	}

	/** readonly variables: they cannot be set or unset */
	private final java.util.Set<String> readonlyVariables = ConcurrentHashMap.newKeySet();

	private final java.util.Set<String> readonlyFunctions = ConcurrentHashMap.newKeySet();

	/** readonly -f name */
	public boolean isReadonlyFunction(String name) {
		return readonlyFunctions.contains(name);
	}

	public void setReadonlyFunction(String name) {
		readonlyFunctions.add(name);
	}

	public boolean isReadonly(String name) {
		// (SHELLOPTS and BASHOPTS: set -o and shopt change them)
		return readonlyVariables.contains(name) || (name.equals("SHELLOPTS") || name.equals("BASHOPTS")) && !unsetSpecials.contains(name);
	}

	public void setReadonly(String name) {
		readonlyVariables.add(name);
	}

	/** a function's readonly local is gone: its name is not readonly (unless it was before) */
	public void clearReadonly(String name) {
		readonlyVariables.remove(name);
	}

	/** declare -l (l) and -u (u): an assigned value is made lower or upper case */
	private final Map<String,Character> caseVariables = new ConcurrentHashMap<>();

	public Character getCaseAttribute(String name) {
		return caseVariables.get(name);
	}

	public void setCaseAttribute(String name, Character attr) {
		if( attr == null ) {
			caseVariables.remove(name);
		} else {
			caseVariables.put(name, attr);
		}
	}

	/** hash: name -> {path, int[] {hits}}, the programs found on PATH (PATH=... forgets them) */
	/** (hash lists it in bash's order: its table has 256 buckets) */
	public final Map<String,Object []> hashTable = java.util.Collections.synchronizedMap(new BashHashTable<>(256));

	/** RANDOM, SECONDS ... after unset: ordinary variables from then on, as in bash */
	public final java.util.Set<String> unsetSpecials = ConcurrentHashMap.newKeySet();

	/** bash's generator for $RANDOM (the minimal standard one), so RANDOM=n gives what bash gives */
	private long randomSeed = (System.nanoTime() ^ ProcessHandle.current().pid()) & 0x7fffffffL;
	private int lastRandom;

	public synchronized void seedRandom(long seed) {
		randomSeed = seed & 0xffffffffL;
		lastRandom = 0;
	}

	/** the next $RANDOM: 0-32767, never the same twice in a row */
	public synchronized int random() {
		int ret;
		do {
			long r = randomSeed == 0 ? 123459876 : randomSeed;
			long h = r/127773;
			long l = r%127773;
			long t = 16807*l-2836*h;
			randomSeed = t < 0 ? t+0x7fffffff : t;
			ret = (int) (((randomSeed >> 16) ^ (randomSeed & 65535)) & 32767);
		} while( ret == lastRandom );
		lastRandom = ret;
		return ret;
	}

	/**
	 * $SECONDS counts from here (SECONDS=n moves it), in whole seconds since 1970 as bash's
	 * shell_start_time: $EPOCHSECONDS-$SECONDS is always the start
	 */
	private volatile long secondsStart = System.currentTimeMillis()/1000;

	public long seconds() {
		return System.currentTimeMillis()/1000-secondsStart;
	}

	/** when the shell started (moved by SECONDS=n, as bash's shell_start_time), in seconds since 1970 */
	public long startSeconds() {
		return secondsStart;
	}

	public void setSeconds(long n) {
		secondsStart = System.currentTimeMillis()/1000-n;
	}

	/** declare x, declare -a a: names declared with no value (unset takes them off) */
	public final java.util.Set<String> declaredUnset = ConcurrentHashMap.newKeySet();

	/** variables declared with declare -i: an assignment's value is arithmetic */
	private final java.util.Set<String> integerVariables = ConcurrentHashMap.newKeySet();

	public boolean isInteger(String name) {
		return integerVariables.contains(name);
	}

	/** some variable is declared -i */
	public boolean hasIntegers() {
		return !integerVariables.isEmpty();
	}

	public void setInteger(String name, boolean integer) {
		if( integer ) {
			integerVariables.add(name);
		} else {
			integerVariables.remove(name);
		}
	}

	/** how many $( ) have run (an assignment's status is that of its $( ), if it has one) */
	private final java.util.concurrent.atomic.AtomicLong substitutions = new java.util.concurrent.atomic.AtomicLong();

	public long substitutionCount() {
		return substitutions.get();
	}

	public void substitutionDone(int code) {
		status(code);
		substitutions.incrementAndGet();
	}

	public int getLastExitCode() {
		return status();
	}


	public Object removeEnvironmentVariables(String name) {
		return envRemove(name);
	}

	/**
	 * Where each alias was defined by the new executor (the script and its line): as in bash, an
	 * alias is not used on the line that defines it.
	 */
	public final Map<String,String> aliasLines = new java.util.concurrent.ConcurrentHashMap<>();

	public Object getAlias(String name) {
		return alias.get(name);
	}

	public Map<String, Object> getAliases() {

		return Collections.unmodifiableMap(alias);
	}

	public void setAlias(String name, Object val) {
		if( val == null ) {
			alias.remove(name);
		} else {
			alias.put(name, val);		
		}
	}

	public void removeAlias(String name) {
		alias.remove(name);		
	}

	public void clearAliases() {
		alias.clear();		
	}

	/**
	 * pwd with the home directory shown as "~", as in a bash prompt. Only whole path
	 * elements match: /home/tony2 is not under /home/tony.
	 */
	public static String abbreviateHome(String pwd, String home) {
		if( home != null && home.length() > 1 && home.endsWith("/")) {
			home = home.substring(0, home.length()-1);
		}
		// (HOME=/ abbreviates nothing, as in bash)
		if( home == null || home.isEmpty() || home.equals("/") || !(pwd.equals(home) || pwd.startsWith(home+"/"))) {
			return pwd;
		}
		return "~"+pwd.substring(home.length());
	}

	public void setTree(VirtualFileSourceFactory tree) {
		this.tree = tree;		
	}

	private Map<ConsoleMetaSignal,List<String>> signalHandlers = new ConcurrentSkipListMap<>();
	public void registerHandler(ConsoleMetaSignal signal, String action) {
		metaTraps().computeIfAbsent(signal, k -> new CopyOnWriteArrayList<>()).add(action);
	}

	/** trap action EXIT/ERR/RETURN/DEBUG: the action replaces the one before; null removes it */
	public void setTrap(ConsoleMetaSignal signal, String action) {
		StageState st = stage.get();
		if( signal == ConsoleMetaSignal.Exit && st != null ) {
			st.ownExitTrap = true;
			st.exitTrap = action == null ? null : new CopyOnWriteArrayList<>(List.of(action));
			return;
		}
		Map<ConsoleMetaSignal,List<String>> meta = signal == ConsoleMetaSignal.Exit ? signalHandlers : metaTraps();
		if( action == null ) {
			meta.remove(signal);
		} else {
			meta.put(signal, new CopyOnWriteArrayList<>(List.of(action)));
		}
	}

	/** trap action SIG: the action replaces the one before; null removes it */
	public void setTrap(ShellContext ctx, Sig signal, String action) {
		if( SignalState.IGNORED_AT_START.contains(signal.getNumber()) || ignoredAtStart.contains(signal.getNumber())) {
			// (ignored when the shell started: it cannot be trapped or reset)
			return;
		}
		Map<Integer,List<ConsoleSignalHandler>> traps = osTraps();
		if( traps == osSignalHandlers ) {
			// (the shell's own: a stage's '' is for its programs only through its trap)
			ignoreForPrograms(signal, action != null && action.isEmpty());
		}
		if( action == null ) {
			traps.remove(signal.getNumber());
		} else {
			List<ConsoleSignalHandler> list = new CopyOnWriteArrayList<>();
			list.add(new ConsoleSignalHandler(ctx, action));
			traps.put(signal.getNumber(), list);
		}
	}

	/** the signals ignored when the shell started, and the shell's own handlers */
	/** (a holder: the static block that registers the handlers runs before the fields below it) */
	private static final class SignalState {
		static final java.util.Set<Integer> IGNORED_AT_START = java.util.concurrent.ConcurrentHashMap.newKeySet();
		static final Map<Integer,OsSignals.Handler> HANDLERS = new ConcurrentHashMap<>();
	}

	/**
	 * trap '' SIG: the shell ignores it for real, so the programs it starts ignore it too (as
	 * bash's SIG_IGN, which exec keeps); another trap gives it back to the shell's handler.
	 */
	private static void ignoreForPrograms(Sig signal, boolean ignore) {
		OsSignals.Handler handler = SignalState.HANDLERS.get(signal.getNumber());
		if( handler == null || signal.getName().equals("INT") || signal.getName().equals("CHLD")) {
			return;
		}
		try {
			if( ignore ) {
				OsSignals.ignore(signal);
			} else {
				OsSignals.install(signal, handler);
			}
		} catch (Exception e) {
		}
	}

	/**
	 * The signals this shell started ignoring as a script run by another one (no #!: run in its
	 * process, as bash runs it in a new one): those the other ignored (trap '' SIG), which bash's
	 * would get ignored, so they cannot be trapped and trap -p shows them.
	 */
	private final java.util.Set<Integer> ignoredAtStart = ConcurrentHashMap.newKeySet();

	/** this shell starts ignoring signals (see ignoredAtStart) */
	public void inheritIgnored(java.util.Set<Integer> signals) {
		ignoredAtStart.addAll(signals);
		for(int n : signals) {
			osSignalHandlers.computeIfAbsent(n, k -> new CopyOnWriteArrayList<>(List.of(new ConsoleSignalHandler(null, ""))));
		}
	}

	/** trap -p: the signals ignored at start show as '' */
	private void addIgnoredAtStart() {
		for(int n : SignalState.IGNORED_AT_START) {
			osSignalHandlers.computeIfAbsent(n, k -> new CopyOnWriteArrayList<>(List.of(new ConsoleSignalHandler(null, ""))));
		}
	}

	/**
	 * kill -SIG $$: run the trap for the signal in ctx (as if the shell got it).
	 * @return false if there is no trap for it ('' ignores it: true)
	 */
	public boolean runOsTrap(int signum, ShellContext ctx) {
		List<ConsoleSignalHandler> handlers = trapsFor(ctx).get(signum);
		if( handlers == null || handlers.isEmpty()) {
			return false;
		}
		String action = handlers.get(handlers.size()-1).action;
		int saved = getLastExitCode();
		Integer savedLine = ctx.trapLine;
		String savedCommand = ctx.currentCommand;
		int savedLineDepth = ctx.trapLineDepth;
		if( ctx.trapLine == null || ctx.functionDepth() > ctx.trapLineDepth ) {
			ctx.trapLine = ctx.currentLine();
			ctx.trapLineDepth = ctx.functionDepth();
		}
		// $BASH_TRAPSIG: the signal's number while its trap runs
		Object savedSig = ctx.getVariable("BASH_TRAPSIG");
		ctx.setVariable("BASH_TRAPSIG", String.valueOf(signum));
		Integer savedTrapStatus = ctx.trapStatus;
		int savedTrapDepth = ctx.trapFunctionDepth;
		ctx.trapStatus = saved;
		ctx.trapFunctionDepth = ctx.functionDepth();
		try {
			runCode(ctx, action);
		} catch (us.bringardner.fsh.signal.FshException e) {
			throw e;
		} catch (Exception e) {
			ctx.stderr.println(e.getMessage());
		} finally {
			setLastExitCode(saved);
			ctx.trapLine = savedLine;
			ctx.trapLineDepth = savedLineDepth;
			ctx.currentCommand = savedCommand;
			ctx.setVariable("BASH_TRAPSIG", savedSig);
			ctx.trapStatus = savedTrapStatus;
			ctx.trapFunctionDepth = savedTrapDepth;
		}
		return true;
	}

	/** the traps, as trap -p prints them: {name, action}, EXIT first, then by signal number */
	public List<String[]> traps() {
		List<String[]> ret = new ArrayList<>();
		StageState st = stage.get();
		java.util.function.BiConsumer<ConsoleMetaSignal,String> meta = (s, name) -> {
			List<String> a = s == ConsoleMetaSignal.Exit ? (st != null && st.ownExitTrap ? st.exitTrap : signalHandlers.get(s)) : metaTraps().get(s);
			if( a != null && !a.isEmpty()) {
				ret.add(new String[] {name, a.get(a.size()-1)});
			}
		};
		meta.accept(ConsoleMetaSignal.Exit, "EXIT");
		Map<Integer,String> names = Trap.getLocalSignals();
		for(Map.Entry<Integer, List<ConsoleSignalHandler>> e : osTraps().entrySet()) {
			if( !e.getValue().isEmpty()) {
				String n = names.get(e.getKey());
				ret.add(new String[] {"SIG"+(n == null ? ""+e.getKey() : n), e.getValue().get(e.getValue().size()-1).action});
			}
		}
		meta.accept(ConsoleMetaSignal.Debug, "DEBUG");
		meta.accept(ConsoleMetaSignal.Return, "RETURN");
		meta.accept(ConsoleMetaSignal.Err, "ERR");
		return ret;
	}

	/**
	 * Run the ERR, RETURN (or DEBUG) trap in ctx, so $1 and local variables are the running
	 * function's; $? is kept. A trap does not run inside its own action.
	 * @return the trap's status (0 if it did not run)
	 */
	public int runTrap(ConsoleMetaSignal signal, ShellContext ctx) {
		List<String> actions = metaTraps().get(signal);
		if( actions == null || actions.isEmpty() || trapsRunning.get().contains(signal)) {
			return 0;
		}
		if( signal == ConsoleMetaSignal.Return && trapsRunning.get().contains(ConsoleMetaSignal.Debug)) {
			// (not for the functions the DEBUG trap calls, as bash's)
			return 0;
		}
		int saved = getLastExitCode();
		int status = 0;
		trapsRunning.get().push(signal);
		Integer savedLine = ctx.trapLine;
		String savedCommand = ctx.currentCommand;
		// (the line the shell is on: the command the trap ran for goes on with it)
		int shellLine = ctx.line;
		int savedLineDepth = ctx.trapLineDepth;
		if( ctx.trapLine == null || ctx.functionDepth() > ctx.trapLineDepth ) {
			ctx.trapLine = ctx.currentLine();
			ctx.trapLineDepth = ctx.functionDepth();
		}
		try {
			for(String code : actions) {
				runCode(ctx, code);
			}
			status = getLastExitCode();
		} catch (us.bringardner.fsh.signal.FshException e) {
			throw e;
		} catch (Exception e) {
			ctx.stderr.println(e.getMessage());
		} finally {
			trapsRunning.get().pop();
			setLastExitCode(saved);
			ctx.trapLine = savedLine;
			ctx.trapLineDepth = savedLineDepth;
			ctx.currentCommand = savedCommand;
			ctx.line = shellLine;
		}
		return status;
	}

	private  Map<Integer,List<ConsoleSignalHandler>> osSignalHandlers = new ConcurrentSkipListMap<>();

	public void registerHandler(ShellContext ctx,final Sig signal, String action) {
		ConsoleSignalHandler handler = new ConsoleSignalHandler(ctx,action);
		osSignalHandlers.computeIfAbsent(signal.getNumber(), k -> new CopyOnWriteArrayList<>()).add(handler);
	}

	public void addFunction(ShellFunction function) {
		functions.put(function.getName(), function);		
	}

	public FileDiscriptor getFileDistcriptor(int id) {
		return getFiles().get(id);
	}

	public void setFileDistcriptor(FileDiscriptor fd) {
		closeFileDistcriptor(fd.id);
		getFiles().put(fd.id,fd);
	}

	public FileDiscriptor closeFileDistcriptor(int id) {
		FileDiscriptor ret = getFiles().remove(id);
		StageState st = stage.get();
		if( ret != null) {
			if( ret.source == FileDiscriptor.SHARED || st != null && st.inheritedFds != null && st.inheritedFds.contains(ret)) {
				// (a copy, or the shell's own in a stage: the stream stays open)
				if( ret.out != null ) {
					ret.out.flush();
				}
			} else if (ret.source instanceof IRandomAccessStream) {
				IRandomAccessStream rad = (IRandomAccessStream) ret.source ;
				try {
					rad.close();
				} catch (IOException e) {
					e.printStackTrace();
				}
			} else {
				if( ret.out != null) {
					close(this, ret.out);
				}
				if( ret.in !=null) {
					close(this,ret.in);
				}
			}
		}
		return ret;
	}

	/**
	 * Forget a file descriptor without closing its stream (n>&m- moved it to n).
	 */
	/** a coproc's descriptors: {name, index} (closing one sets NAME[index] to -1, as bash's) */
	public final Map<Integer,String[]> coprocFds = new java.util.concurrent.ConcurrentHashMap<>();

	/** {name}>file descriptors, which stay after the command that opened them */
	public final Map<Integer,FileDiscriptor> keptFds = new java.util.concurrent.ConcurrentHashMap<>();

	public FileDiscriptor removeFileDistcriptor(int id) {
		return getFiles().remove(id);
	}

	/**
	 * The descriptors above 2 the process was started with (fsh script 3&lt;file 5&gt;out) go in
	 * the shell's table, as bash has them; they are reached through /dev/fd.
	 */
	public void importInheritedDescriptors() {
		int[] given = NativeKeyboard.inheritedDescriptors();
		for (int i = 0; i+1 < given.length; i += 2) {
			int fd = given[i];
			int mode = given[i+1];
			String path = "/dev/fd/"+fd;
			try {
				FileDiscriptor f = null;
				if( mode == 0 || mode == 2 ) {
					f = new FileDiscriptor(fd, new java.io.FileInputStream(path), null);
				}
				if( mode == 1 || mode == 2 ) {
					// (appending: the file is not truncated, its offset is the one it was given)
					PrintStream out = new PrintStream(new java.io.FileOutputStream(path, true), true, us.bringardner.fsh.RawUtf8.CHARSET);
					if( f == null ) {
						f = new FileDiscriptor(fd, out, null);
					} else {
						f.setOut(out);
					}
				}
				if( f != null ) {
					getFiles().put(fd, f);
				}
			} catch (IOException | RuntimeException e) {
				// (one that cannot be reached is left out)
			}
		}
	}

	public Map<Integer,FileDiscriptor> getFiles() {
		StageState st = stage.get();
		if( st != null && st.files != null ) {
			// a pipe stage's or job's own
			return st.files;
		}
		if( files == null) {
			synchronized (this) {
				if( files == null) {
					// (stages copy it while the shell changes it: see enterStage)
					files = new java.util.concurrent.ConcurrentSkipListMap<Integer, Console.FileDiscriptor>();
					files.put(0,new FileDiscriptor(0,getStdIn()));
					files.put(1,new FileDiscriptor(1,getStdOut()));
					files.put(2,new FileDiscriptor(2,getStdErr()));
				}
			}
		}
		return files;
	}

	public ShellFunction getFunction(String name) {
		return functions.get(name);
	}

	public Map<String, ShellFunction> getFunctions() {
		return Collections.unmodifiableMap(functions);
	}

	public boolean removeFunction(String name) {
		if( readonlyFunctions.contains(name)) {
			// readonly -f: it stays
			return false;
		}
		return functions.remove(name) !=null;
	}

	public void addJob(IJob job) {
		lastPid = jobManager.addJob(job);
		if( isInteractive || isOptionEnabled(Option.Monitor)) {
			// (fg and bg take only these, as bash's)
			jobManager.startedWithJobControl(job);
		}
	}

	/** job control is on: an interactive shell, or set -m */
	public boolean jobControl() {
		return isInteractive || isOptionEnabled(Option.Monitor);
	}

	@Override
	public void handleSignal(ConsoleSignal signal)  {
		if( state == null) {
			// non interactive console
		} else if( state == ConsoleState.ReadLine) {
			if(signal==ConsoleSignal.Hup) {
				/*
				 * The shell exits by default upon receipt of a SIGHUP. Before exiting, an interactive shell resends the SIGHUP to all jobs, running or stopped.
				 * 	 The shell sends SIGCONT to stopped jobs to ensure that they receive the SIGHUP (See Job Control, for more information about running and stopped jobs). 
				 */
				List<IJob> ijobs = jobManager.getJobs();

				for(IJob job :ijobs) {
					if( job.getState() != JobState.Termnated) {
						if( job.getState() == JobState.Suspended) {
							job.handleSignal(ConsoleSignal.Continue);
						}
						job.handleSignal(ConsoleSignal.Hup);
					}
				}
				throw new ExitException(null, status());
			}			
		} else {
			IJob job = foregroundJobs.peekLast();
			if( job !=null) {
				job.handleSignal(signal);
			}

		}



	}	


	public void handleSignal(int pid,ConsoleSignal signal)  {
		IJob job = findJob(pid);
		if( job !=null) {
			job.handleSignal(signal);
		}

	}

	/**
	 * Run code in ctx (a trap's action, a sourced file, find -exec): a syntax error is reported,
	 * status 2.
	 */
	public int runCode(ShellContext ctx, String code) throws IOException {
		// (set -x shows a trap's commands one level in, as bash's)
		ctx.substitutionLevel++;
		String builtin = ctx.builtin;
		ctx.builtin = null;
		try {
			return us.bringardner.fsh.exec.Executor.run(ctx, code);
		} finally {
			ctx.substitutionLevel--;
			ctx.builtin = builtin;
		}
	}

	public int executeScript(ShellContext sc,String code)  {
		int ret = 0;
		try {

			if( isOptionEnabled(Option.PrintLinesAsRead)) {
				verbose(sc.stderr, code);
			}

			// (not stripped: leading blank lines count for $LINENO and messages)
			return us.bringardner.fsh.exec.Executor.script(sc, code);

		} catch(us.bringardner.fsh.signal.SignalException e) {
			// Ctrl-C or kill ended the job
			return e.exitCode();
		} catch(ExitException e) {
			ret = e.exitCode;
			handleMetaSignal(ConsoleMetaSignal.Exit);
			if( e.message != null ) {
				sc.stderr.println(e);
			}
			stop();

			if(!isInteractive) {
				Console.exit(this,ret);
			} else {
				KeyboardReader kb = getKeyboadReader(false);
				if (kb instanceof ConsoleFrame) {
					ConsoleFrame cf = (ConsoleFrame) kb;
					cf.dispose();
				}
			}
		} catch(Exception e) {
			//e.printStackTrace();
			ret = 1;
			sc.stderr.println(e.getMessage() != null ? e.getMessage() : e.toString());
			if( isOptionEnabled(Option.VerboseError)) {
				logError("", e);
			}
			handleMetaSignal(ConsoleMetaSignal.Err);
		}

		return ret;
	}

	/** how deep executeScript is (eval and source call it too): the EXIT trap runs at the end of the outermost */
	private int executeDepth = 0;

	/**
	 * Run the EXIT trap, once (when a script ends or exits).
	 */
	/**
	 * A subshell's own EXIT trap: the shell's is put aside while it runs (bash does not give it to
	 * the subshell) and the subshell's runs when it ends, with $? its status.
	 * @return the shell's EXIT trap, for {@link #endSubshellTrap(List, int)}
	 */
	public List<String> beginSubshellTrap() {
		return signalHandlers.remove(ConsoleMetaSignal.Exit);
	}

	public int endSubshellTrap(List<String> shells, int status) {
		return endSubshellTrap(shells, status, null);
	}

	/** endSubshellTrap, the trap run in ctx (the subshell's: its output goes where the subshell's does) */
	public int endSubshellTrap(List<String> shells, int status, ShellContext ctx) {
		int ret = status;
		if( ctx != null && exitTrapRanAt != null && exitTrapRanAt == ctx.subshellLevel ) {
			// (the subshell's ran as it exited; the shell's may run later)
			exitTrapRanAt = null;
			signalHandlers.remove(ConsoleMetaSignal.Exit);
			if( shells != null ) {
				signalHandlers.put(ConsoleMetaSignal.Exit, shells);
			}
			return ret;
		}
		List<String> actions = signalHandlers.remove(ConsoleMetaSignal.Exit);
		if( actions != null ) {
			// (exit in it ends just the subshell, with its status)
			setLastExitCode(status);
			for(String action : actions) {
				try {
					us.bringardner.fsh.exec.Executor.run(ctx != null ? ctx : new ShellContext(this), action);
				} catch (ExitException e) {
					ret = e.exitCode;
					break;
				} catch (Exception e) {
					if( !(e instanceof us.bringardner.fsh.signal.SignalException)) {
						getStdErr().println(e.getMessage());
					}
				}
			}
		}
		if( shells != null ) {
			signalHandlers.put(ConsoleMetaSignal.Exit, shells);
		}
		return ret;
	}

	/** a pipe stage ends: the EXIT trap it set runs (an exit in it gives the stage's status) */
	public int endStage(ShellContext ctx, int status) {
		StageState st = stage.get();
		if( st == null || st.exitTrap == null ) {
			return status;
		}
		List<String> actions = st.exitTrap;
		st.exitTrap = null;
		int ret = status;
		setLastExitCode(status);
		for(String action : actions) {
			try {
				us.bringardner.fsh.exec.Executor.run(ctx, action);
			} catch (ExitException e) {
				ret = e.exitCode;
				break;
			} catch (Exception e) {
				if( !(e instanceof us.bringardner.fsh.signal.SignalException)) {
					getStdErr().println(e.getMessage());
				}
			}
		}
		return ret;
	}

	/**
	 * exit: the EXIT trap runs there (in a function, $FUNCNAME is it), as bash's.
	 * @return the status to exit with (an exit in the trap gives its own)
	 */
	public int runExitTrapAt(ShellContext ctx, int status) {
		if( exitTrapRunning || exitTrapRanAt != null && exitTrapRanAt == ctx.subshellLevel ) {
			// (exit in the EXIT trap, or after it: not again, even if it set another, as bash's)
			return status;
		}
		List<String> actions = signalHandlers.remove(ConsoleMetaSignal.Exit);
		if( actions == null ) {
			return status;
		}
		exitTrapRunning = true;
		exitTrapRanAt = ctx.subshellLevel;
		setLastExitCode(status);
		// ($BASH_COMMAND in it is the command it ran for; its $LINENO is its own, as bash's)
		boolean savedKeep = ctx.keepCommand;
		ctx.keepCommand = true;
		try {
			for(String action : actions) {
				try {
					us.bringardner.fsh.exec.Executor.run(ctx, action);
				} catch (ExitException e) {
					return e.exitCode;
				} catch (Exception e) {
					if( !(e instanceof us.bringardner.fsh.signal.SignalException)) {
						getStdErr().println(e.getMessage());
					}
				}
			}
		} finally {
			ctx.keepCommand = savedKeep;
			exitTrapRunning = false;
		}
		return status;
	}

	/** the shell's EXIT trap is running (it does not run again, as bash's SIG_INPROGRESS) */
	private volatile boolean exitTrapRunning;
	/** the (sub)shell level whose EXIT trap has run as it exits (0: the shell's), or null */
	private volatile Integer exitTrapRanAt;

	private void runExitTrap() {
		if( exitTrapRunning || exitTrapRanAt != null && exitTrapRanAt == 0 ) {
			return;
		}
		List<String> actions = signalHandlers.remove(ConsoleMetaSignal.Exit);
		if( actions != null ) {
			exitTrapRunning = true;
			try {
				for(String action : actions) {
					try {
						executeScript(action);
					} catch (Exception e) {
						if( !(e instanceof us.bringardner.fsh.signal.SignalException)) {
							getStdErr().println(e.getMessage());
						}
					}
				}
			} finally {
				exitTrapRunning = false;
			}
		}
	}

	public int executeScript(String code)  {
		executeDepth++;
		try {
			return executeScript0(code);
		} finally {
			if( --executeDepth == 0 && !isInteractive ) {
				// the script has ended
				runExitTrap();
			}
		}
	}

	private int executeScript0(String code)  {
		return executeScript0(code, 1);
	}

	/** a new context for a script (its standard input, output and error the console's) */
	private ShellContext scriptContext() {
		ShellContext sc = new ShellContext(this);
		sc.stdin = getStdIn();
		sc.stdout = getStdOut();
		sc.stderr = getStdErr();
		if( isKeyboard(sc.stdin)) {
			sc.stdin = new NativeKeyboard();
		}
		return sc;
	}

	private int executeScript0(String code, int firstLine)  {
		return executeScript0(code, firstLine, scriptContext());
	}

	/** code in sc (a script read a command at a time runs them all in one: exec >file stays) */
	private int executeScript0(String code, int firstLine, ShellContext sc)  {
		int ret = 0;

		try {

			if( isOptionEnabled(Option.PrintLinesAsRead)) {
				verbose(sc.stderr, code);
			}

			// (not stripped: leading blank lines count for $LINENO and messages)
			ret = us.bringardner.fsh.exec.Executor.script(sc, code, firstLine);
			if( ret != 0 && isInteractive && isOptionEnabled(Option.ExitImediately)) {
				Console.exit(sc.console, ret);
			}
			return ret;

		} catch(ExitException e) {
			ret = e.exitCode;
			exitBuiltinRan = true;
			runExitTrap();
			if(e.message!=null) {
				sc.stderr.println(e.message);
			}
			stop();

			if(!isInteractive) {
				Console.exit(this,ret);
			} else {
				KeyboardReader kb = getKeyboadReader(false);
				if (kb instanceof ConsoleFrame) {
					ConsoleFrame cf = (ConsoleFrame) kb;
					cf.dispose();
				}
			}
		} catch(Exception e) {
			//e.printStackTrace();
			ret = 1;
			String msg = e.getMessage();
			if( msg== null) {
				msg = e.toString();
				int idx = msg.lastIndexOf('.');
				msg = msg.substring(idx+1);
			}
			sc.stderr.println(msg);
			if( isOptionEnabled(Option.VerboseError)) {
				e.printStackTrace(sc.stderr);
			}
			handleMetaSignal(ConsoleMetaSignal.Err);
		}

		return ret;
	}
}

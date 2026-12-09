package us.bringardner.fsh;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.fileproxy.FileProxyFactory;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/**
 * What a hosted shell (see {@link Console#hosted(HostedSettings)}) is given in place of the
 * system it runs on: a shell inside another program, such as a web page's terminal, where the
 * person at the keyboard must not reach the server's own disk, programs or environment.
 * <p>
 * A hosted shell starts on {@link #root()} (an empty in-memory file system unless one is given),
 * has only the environment given here, runs no program of the system, keeps no history file, and
 * refuses the commands of {@link #disabledCommands()} and the file systems of
 * {@link #blockedFactories()}. Connections made with <code>connect</code> go under the root as in
 * any fsh.
 *
 * @since 2.0.1
 */
public final class HostedSettings {

	/**
	 * Commands a hosted shell does not have by default: they act on the server's own processes or
	 * terminal (kill, exec, ulimit, umask, enable, suspend, bind), run the editors (edit, browse and view run on the session's own terminal when the keyboard has one; an editor plugin that is not terminal-aware reports that it cannot run here), or use the server's own
	 * keychain (cred).
	 */
	public static final Set<String> DEFAULT_DISABLED = Collections.unmodifiableSet(new LinkedHashSet<>(java.util.List.of(
			"kill", "exec", "ulimit", "umask", "enable", "suspend", "bind",
			"fshterminal", "terminalbrowser", "cred", "hostname", "whoami", "uname")));

	/** the file systems a hosted shell can't connect: the server's own disk */
	public static final Set<String> DEFAULT_BLOCKED_FACTORIES = Collections.unmodifiableSet(new LinkedHashSet<>(java.util.List.of(
			FileProxyFactory.FACTORY_ID, "file", "local")));

	private final FileSource root;
	private final Map<String, String> environment;
	private final Set<String> disabledCommands;
	private final Set<String> blockedFactories;
	private final Map<String, FileSource> mounts;
	private final String knownHostsFile;

	private HostedSettings(Builder b) {
		this.root = b.root;
		this.environment = Collections.unmodifiableMap(new LinkedHashMap<>(b.environment));
		this.disabledCommands = Collections.unmodifiableSet(new LinkedHashSet<>(b.disabledCommands));
		this.blockedFactories = Collections.unmodifiableSet(new LinkedHashSet<>(b.blockedFactories));
		this.mounts = Collections.unmodifiableMap(new LinkedHashMap<>(b.mounts));
		this.knownHostsFile = b.knownHostsFile;
		this.userFolder = b.userFolder;
	}

	/**
	 * The known_hosts file (a path of the server) that this shell's SFTP connections check, and
	 * <code>trust-host</code> adds to: the shell's own, so that one user's trust is not another's. Null: none.
	 */
	public String knownHostsFile() {
		return knownHostsFile;
	}

	private final String userFolder;

	/**
	 * The folder of the server (a path) that is this shell's own / : a file the person names in a
	 * connection setting (an identityFile, say) is read from there and nowhere else. Null: none.
	 */
	public String userFolder() {
		return userFolder;
	}

	/** folders connected under / when the shell starts (name: a folder at /name), e.g. a server folder the user may reach */
	public Map<String, FileSource> mounts() {
		return mounts;
	}

	/** where the shell starts: its /, or null for a new in-memory file system */
	public FileSource root() {
		return root;
	}

	/** the shell's environment: nothing of the server's */
	public Map<String, String> environment() {
		return environment;
	}

	/** names of commands the shell does not have (lower case) */
	public Set<String> disabledCommands() {
		return disabledCommands;
	}

	/** ids of file systems <code>connect</code> refuses (lower case) */
	public Set<String> blockedFactories() {
		return blockedFactories;
	}

	public boolean disables(String command) {
		return command != null && disabledCommands.contains(command.toLowerCase(java.util.Locale.ROOT));
	}

	public boolean blocks(String factoryId) {
		return factoryId != null && blockedFactories.contains(factoryId.trim().toLowerCase(java.util.Locale.ROOT));
	}

	public static Builder builder() {
		return new Builder();
	}

	/** a new in-memory root (what a hosted shell starts on when none is given) */
	static FileSource newMemoryRoot() throws IOException {
		return new MemoryFileSourceFactory().createFileSource("/");
	}

	public static final class Builder {
		private FileSource root;
		private final Map<String, String> environment = new LinkedHashMap<>();
		private final Set<String> disabledCommands = new LinkedHashSet<>(DEFAULT_DISABLED);
		private final Set<String> blockedFactories = new LinkedHashSet<>(DEFAULT_BLOCKED_FACTORIES);
		private final Map<String, FileSource> mounts = new LinkedHashMap<>();
		private String knownHostsFile;
		private String userFolder;

		private Builder() {
		}

		/** the folder the shell has as /: it and everything under it is all the shell starts with */
		public Builder root(FileSource root) {
			this.root = root;
			return this;
		}

		/** dir is connected at /name when the shell starts (name: one name, not a path) */
		public Builder mount(String name, FileSource dir) {
			if( name == null || name.isEmpty() || name.indexOf('/') >= 0 || name.equals(".") || name.equals("..") ) {
				throw new IllegalArgumentException("A mount is named by one name: "+name);
			}
			mounts.put(name, dir);
			return this;
		}

		/** the shell's own known_hosts file, as a path of the server (see {@link HostedSettings#knownHostsFile()}) */
		public Builder knownHostsFile(String path) {
			this.knownHostsFile = path;
			return this;
		}

		/** the folder of the server that is the shell's own / (see {@link HostedSettings#userFolder()}) */
		public Builder userFolder(String path) {
			this.userFolder = path;
			return this;
		}

		/** a variable of the shell's environment (HOME, USER, TERM ...) */
		public Builder env(String name, String value) {
			environment.put(name, value);
			return this;
		}

		/** the shell does not have this command (as well as the default ones) */
		public Builder disable(String command) {
			disabledCommands.add(command.toLowerCase(java.util.Locale.ROOT));
			return this;
		}

		/** the shell has this command after all */
		public Builder enable(String command) {
			disabledCommands.remove(command.toLowerCase(java.util.Locale.ROOT));
			return this;
		}

		/** <code>connect</code> refuses this file system (as well as the default ones) */
		public Builder blockFactory(String factoryId) {
			blockedFactories.add(factoryId.trim().toLowerCase(java.util.Locale.ROOT));
			return this;
		}

		public HostedSettings build() {
			return new HostedSettings(this);
		}
	}
}

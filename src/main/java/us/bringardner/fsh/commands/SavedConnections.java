package us.bringardner.fsh.commands;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.browse.SavedConnections.Asker;
import us.bringardner.parley.files.browse.SavedConnections.SaveRefused;
import us.bringardner.parley.files.browse.SavedConnections.SecretChoice;

/**
 * The connections that {@code connect -save} saves, so {@code connect NAME} can make them
 * again. The files, their format and the folder are
 * {@link us.bringardner.parley.files.browse.SavedConnections}' (the files viewer's Favorites use
 * them too); this class is fsh's side: it finds the folder from the shell's variables and asks
 * the questions on the shell's terminal.
 */
public final class SavedConnections {

	/** The Java property that moves the folder of saved connections. */
	public static final String FOLDER_PROPERTY = us.bringardner.parley.files.browse.SavedConnections.FOLDER_PROPERTY;
	/** The environment or shell variable that moves the folder of saved connections. */
	public static final String FOLDER_VARIABLE = us.bringardner.parley.files.browse.SavedConnections.FOLDER_VARIABLE;
	/** Reserved key: the id of the file system. */
	public static final String FACTORY_KEY = us.bringardner.parley.files.browse.SavedConnections.FACTORY_KEY;
	/** Reserved key: the path the file system was connected at. */
	public static final String PATH_KEY = us.bringardner.parley.files.browse.SavedConnections.PATH_KEY;
	/** Reserved key: the name a connection saved with -f FILE was given. */
	public static final String NAME_KEY = us.bringardner.parley.files.browse.SavedConnections.NAME_KEY;
	/** Every reserved key starts with this; none is a setting of a file system. */
	public static final String RESERVED_PREFIX = us.bringardner.parley.files.browse.SavedConnections.RESERVED_PREFIX;

	private SavedConnections() {
	}

	/** The folder the saved connections are in, as a path (not yet checked to exist). */
	public static String folderPath(ShellContext ctx) {
		return us.bringardner.parley.files.browse.SavedConnections.folderPath(name -> {
			Object v = ctx == null ? null : ctx.getVariable(name);
			return v == null ? null : v.toString();
		});
	}

	private static us.bringardner.parley.files.browse.SavedConnections store(ShellContext ctx) throws IOException {
		return new us.bringardner.parley.files.browse.SavedConnections(folder(ctx));
	}

	/** The folder of saved connections. */
	public static FileSource folder(ShellContext ctx) throws IOException {
		return ctx.console.createFileSource(folderPath(ctx));
	}

	/** Why name can't be the name of a saved connection, or null if it can. */
	public static String checkName(String name) {
		return us.bringardner.parley.files.browse.SavedConnections.checkName(name);
	}

	/** The saved connection called name, or null if there isn't one. */
	public static us.bringardner.parley.files.browse.SavedConnections.Saved find(ShellContext ctx, String name) throws IOException {
		return store(ctx).find(name);
	}

	/** The settings in props: everything except the reserved keys. */
	public static Properties settingsOf(Properties props) {
		return us.bringardner.parley.files.browse.SavedConnections.settingsOf(props);
	}

	/** True if the name is a saved connection in the folder. */
	public static boolean exists(ShellContext ctx, String name) throws IOException {
		return store(ctx).exists(name);
	}

	/** The names of the saved connections in the folder, in order. */
	public static List<String> names(ShellContext ctx) throws IOException {
		return store(ctx).names();
	}

	/**
	 * connect -save with no arguments: one line for each saved connection, NAME -> FACTORY PATH.
	 * A secret setting is never shown (only the name, the file system and the path are).
	 *
	 * @return 0, or 1 if a saved connection couldn't be read (the others are still listed)
	 */
	public static int list(ShellContext ctx, String command) throws IOException {
		us.bringardner.parley.files.browse.SavedConnections store = store(ctx);
		int ret = 0;
		for(String n : store.names()) {
			try {
				us.bringardner.parley.files.browse.SavedConnections.Saved s = us.bringardner.parley.files.browse.SavedConnections
						.read(store.getFolder().getChild(n+us.bringardner.parley.files.browse.SavedConnections.SUFFIX), n);
				ctx.stdout.println(n+" -> "+s.factory+(s.path == null ? "" : " "+s.path));
			} catch (IOException e) {
				ctx.stderr.println(command+": can't read the saved connection "+n+": "+e.getMessage());
				ret = 1;
			}
		}
		return ret;
	}

	/** connect -save -remove NAME. */
	public static int remove(ShellContext ctx, String command, String name) throws IOException {
		us.bringardner.parley.files.browse.SavedConnections store = store(ctx);
		if( !store.exists(name)) {
			ctx.stderr.println(command+": there is no saved connection called '"+name+"'");
			return 1;
		}
		if( !store.remove(name)) {
			ctx.stderr.println(command+": couldn't remove "+name);
			return 1;
		}
		return 0;
	}

	/**
	 * connect -save /where NAME [-f FILE]: saves the connection that is at where.
	 *
	 * @param file where to write it instead of the folder (-f FILE), or null
	 * @return the command's status; a message has been printed when it isn't 0
	 */
	public static int save(ShellContext ctx, String command, String where, String name, FileSource file) throws IOException {
		String problem = checkName(name);
		if( problem != null ) {
			ctx.stderr.println(command+": "+problem);
			return 2;
		}
		Map<String, FileSource> all = ctx.console.connections();
		String key = where.length() > 1 && where.endsWith("/") ? where.substring(0, where.length()-1) : where;
		FileSource top = all.get(key);
		if( top == null ) {
			ctx.stderr.println(command+": nothing is connected at "+where);
			return 1;
		}
		try {
			store(ctx).save(name, top, key, file, "A connection saved by fsh: connect "+(file != null ? "-f "+file : name), new ShellAsker(ctx));
		} catch (SaveRefused e) {
			ctx.stderr.println(command+": "+e.getMessage());
			return 1;
		}
		ctx.stdout.println("saved "+key+" as "+(file != null ? name+" in "+file : name));
		return 0;
	}

	/** Asks on the shell's terminal. */
	private static final class ShellAsker implements Asker {
		private final ShellContext ctx;

		ShellAsker(ShellContext ctx) {
			this.ctx = ctx;
		}

		@Override
		public boolean canAsk() {
			return CredentialPrompts.canAsk(ctx);
		}

		@Override
		public boolean confirm(String question) throws IOException {
			ctx.stdout.print(question+" [y/N] ");
			ctx.stdout.flush();
			String line = readLine();
			if( line == null ) {
				return false;
			}
			line = line.trim().toLowerCase();
			return line.equals("y") || line.equals("yes");
		}

		@Override
		public SecretChoice askSecret(String setting) throws IOException {
			if( ctx.console.isHosted()) {
				// (a hosted shell never keeps a secret on the server: its keychain, if it has one, is shared by every user)
				ctx.stdout.println(setting+" was given as a value; it is saved as a prompt (asked for each time), not kept on the server.");
				return SecretChoice.PROMPT;
			}
			for(int tries = 0; tries < 3; tries++) {
				ctx.stdout.print(setting+" was given as a value. Save as ref (kept in the keychain) or prompt (asked for each time)? [ref/prompt] ");
				ctx.stdout.flush();
				String line = readLine();
				if( line == null ) {
					return null;
				}
				line = line.trim().toLowerCase();
				if( line.equals("ref") || line.equals("r")) {
					return SecretChoice.REF;
				}
				if( line.equals("prompt") || line.equals("p")) {
					return SecretChoice.PROMPT;
				}
			}
			return null;
		}

		@Override
		public <T> T around(us.bringardner.parley.files.browse.SavedConnections.Action<T> action) throws IOException {
			return CredentialPrompts.with(ctx, action::run);
		}

		/** One line from the shell's input, without the line end; null at the end of the input. */
		private String readLine() throws IOException {
			us.bringardner.fsh.ssh.SshTerminal term = us.bringardner.fsh.ShellCommand.askingTerminal(ctx);
			if( term != null ) {
				// (a remote or web terminal: the answer is typed with its echo, and ends with CR)
				return term.ask("");
			}
			StringBuilder b = new StringBuilder();
			int c = ctx.stdin.read();
			if( c < 0 ) {
				return null;
			}
			while( c >= 0 && c != '\n' ) {
				if( c != '\r' ) {
					b.append((char) c);
				}
				c = ctx.stdin.read();
			}
			return b.toString();
		}
	}
}

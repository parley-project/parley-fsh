package us.bringardner.fsh.commands;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.ConnectionSettings;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.credentials.CredentialException;
import us.bringardner.parley.files.credentials.CredentialProvider;
import us.bringardner.parley.files.credentials.CredentialRef;
import us.bringardner.parley.files.credentials.Credentials;

/**
 * The connections that {@code connect -save} saves, so {@code connect NAME} can make them
 * again: one properties file per connection (NAME.properties), in the same format as
 * {@code connect -f FILE}. The factory id and the path it is connected at are kept under the
 * reserved keys {@link #FACTORY_KEY} and {@link #PATH_KEY}, which no file system uses for a
 * setting.
 * <p>
 * The folder is ~/.parley/fsh/connections; the Java property {@link #FOLDER_PROPERTY} or the
 * variable {@link #FOLDER_VARIABLE} (the environment, or one set in the shell) moves it.
 * A secret is never saved as a value: it is saved as a reference (@keychain:... or @prompt:).
 */
public final class SavedConnections {

	/** The Java property that moves the folder of saved connections. */
	public static final String FOLDER_PROPERTY = "parley.fsh.connections.path";
	/** The environment or shell variable that moves the folder of saved connections. */
	public static final String FOLDER_VARIABLE = "FSH_CONNECTIONS";
	/** Reserved key: the id of the file system. */
	public static final String FACTORY_KEY = "fsh.factory";
	/** Reserved key: the path the file system was connected at. */
	public static final String PATH_KEY = "fsh.path";
	/** Reserved key: the name a connection saved with -f FILE was given. */
	public static final String NAME_KEY = "fsh.name";
	/** Every reserved key starts with this; none is a setting of a file system. */
	public static final String RESERVED_PREFIX = "fsh.";

	static final String SUFFIX = ".properties";
	private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");

	private SavedConnections() {
	}

	/** What a saved connection holds: how to connect it again. */
	public static final class Saved {
		/** The saved name (the file's name without .properties, or the name kept in a file saved with -f). */
		public final String name;
		public final String factory;
		/** The path it was connected at; may be null in a file written by hand. */
		public final String path;
		/** The settings, without the reserved keys. */
		public final Properties settings;

		Saved(String name, String factory, String path, Properties settings) {
			this.name = name;
			this.factory = factory;
			this.path = path;
			this.settings = settings;
		}
	}

	/** The folder the saved connections are in, as a path (not yet checked to exist). */
	public static String folderPath(ShellContext ctx) {
		String ret = System.getProperty(FOLDER_PROPERTY);
		if( ret == null || ret.isBlank()) {
			Object v = ctx == null ? null : ctx.getVariable(FOLDER_VARIABLE);
			ret = v == null ? null : v.toString();
		}
		if( ret == null || ret.isBlank()) {
			Object home = ctx == null ? null : ctx.getVariable("HOME");
			ret = (home == null ? System.getProperty("user.home") : home.toString())+"/.parley/fsh/connections";
		}
		return ret.trim();
	}

	/** The folder of saved connections. */
	public static FileSource folder(ShellContext ctx) throws IOException {
		return ctx.console.createFileSource(folderPath(ctx));
	}

	/** Why name can't be the name of a saved connection, or null if it can. */
	public static String checkName(String name) {
		if( name == null || !VALID_NAME.matcher(name).matches()) {
			return "'"+name+"' isn't a name a connection can be saved under: use letters, digits, '_', '-' and '.', and don't start with '-' or '.'";
		}
		for(String id : FileSourceFactory.getRegisterdFactories()) {
			if( id.equalsIgnoreCase(name)) {
				return "'"+name+"' is the id of a file system, so connect couldn't tell it from the saved connection; use another name";
			}
		}
		return null;
	}

	private static FileSource fileOf(ShellContext ctx, String name) throws IOException {
		return folder(ctx).getChild(name+SUFFIX);
	}

	/** The saved connection called name, or null if there isn't one. */
	public static Saved find(ShellContext ctx, String name) throws IOException {
		if( name == null || !VALID_NAME.matcher(name).matches()) {
			return null;
		}
		FileSource f = fileOf(ctx, name);
		if( !f.exists() || !f.isFile()) {
			return null;
		}
		return read(f, name);
	}

	/** Reads a file saved by -save (or written by hand). */
	public static Saved read(FileSource file, String name) throws IOException {
		Properties all = new Properties();
		try (InputStream in = file.getInputStream()) {
			all.load(in);
		}
		String factory = all.getProperty(FACTORY_KEY);
		if( factory == null || factory.isBlank()) {
			throw new IOException(file+" doesn't say which file system it is for (no "+FACTORY_KEY+" setting)");
		}
		String path = all.getProperty(PATH_KEY);
		String saved = all.getProperty(NAME_KEY);
		return new Saved(saved == null || saved.isBlank() ? name : saved.trim(), factory.trim(),
				path == null || path.isBlank() ? null : path.trim(), settingsOf(all));
	}

	/** The settings in props: everything except the reserved keys. */
	public static Properties settingsOf(Properties props) {
		Properties ret = new Properties();
		for(String key : props.stringPropertyNames()) {
			if( !key.startsWith(RESERVED_PREFIX)) {
				ret.setProperty(key, props.getProperty(key));
			}
		}
		return ret;
	}

	/** True if the name is a saved connection in the folder. */
	public static boolean exists(ShellContext ctx, String name) throws IOException {
		return name != null && VALID_NAME.matcher(name).matches() && fileOf(ctx, name).isFile();
	}

	/** The names of the saved connections in the folder, in order. */
	public static List<String> names(ShellContext ctx) throws IOException {
		List<String> ret = new ArrayList<>();
		FileSource dir = folder(ctx);
		if( !dir.isDirectory()) {
			return ret;
		}
		FileSource[] kids = dir.listFiles();
		if( kids != null ) {
			for(FileSource k : kids) {
				String n = k.getName();
				if( n.endsWith(SUFFIX) && n.length() > SUFFIX.length() && k.isFile()) {
					ret.add(n.substring(0, n.length()-SUFFIX.length()));
				}
			}
		}
		ret.sort(String.CASE_INSENSITIVE_ORDER);
		return ret;
	}

	/**
	 * connect -save with no arguments: one line for each saved connection, NAME -> FACTORY PATH.
	 * A secret setting is never shown (only the name, the file system and the path are).
	 *
	 * @return 0, or 1 if a saved connection couldn't be read (the others are still listed)
	 */
	public static int list(ShellContext ctx, String command) throws IOException {
		int ret = 0;
		for(String n : names(ctx)) {
			try {
				Saved s = read(fileOf(ctx, n), n);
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
		if( !exists(ctx, name)) {
			ctx.stderr.println(command+": there is no saved connection called '"+name+"'");
			return 1;
		}
		FileSource f = fileOf(ctx, name);
		if( !f.delete()) {
			ctx.stderr.println(command+": couldn't remove "+f);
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
		FileSource top = null;
		Map<String, FileSource> all = ctx.console.connections();
		String key = where.length() > 1 && where.endsWith("/") ? where.substring(0, where.length()-1) : where;
		top = all.get(key);
		if( top == null ) {
			ctx.stderr.println(command+": nothing is connected at "+where);
			return 1;
		}
		FileSourceFactory factory = top.getFileSourceFactory();
		Properties props = factory == null ? null : factory.getConnectProperties();
		if( props == null || props.isEmpty()) {
			ctx.stderr.println(command+": the file system at "+where+" has no connection settings to save");
			return 1;
		}

		// what is written, with a secret held as a value turned into a reference
		Properties out = new Properties();
		List<String> literals = new ArrayList<>();
		for(String k : props.stringPropertyNames()) {
			String v = props.getProperty(k);
			if( v == null ) {
				continue;
			}
			if( !v.isEmpty() && factory.isSecretProperty(k) && !CredentialRef.isReference(v)) {
				literals.add(k);
			}
			out.setProperty(k, v);
		}
		literals.sort(String.CASE_INSENSITIVE_ORDER);
		FileSource target = file != null ? file : fileOf(ctx, name);

		if( !literals.isEmpty() && !CredentialPrompts.canAsk(ctx)) {
			// (nobody to ask: a script, or a pipe)
			ctx.stderr.println(command+": "+String.join(", ", literals)+" holds a secret as a value, and there is no one to ask whether to keep it"
					+" in the keychain or ask for it each time; nothing was saved. Save it from an interactive fsh, or connect with a reference such as password=@keychain:parley/NAME");
			return 1;
		}
		if( target.exists()) {
			if( !CredentialPrompts.canAsk(ctx)) {
				ctx.stderr.println(command+": "+(file != null ? target.toString() : "a saved connection called '"+name+"'")+" already exists; nothing was saved");
				return 1;
			}
			if( !askYesNo(ctx, "replace "+(file != null ? target.toString() : name)+"? [y/N] ")) {
				ctx.stderr.println(command+": nothing was saved");
				return 1;
			}
		}

		// the secrets, one question each; nothing is stored until every question is answered
		List<String[]> toStore = new ArrayList<>();
		String host = props.getProperty("host");
		String user = props.getProperty("user");
		boolean first = true;
		for(String k : literals) {
			String answer = askRefOrPrompt(ctx, k);
			if( answer == null ) {
				ctx.stderr.println(command+": nothing was saved");
				return 1;
			}
			if( answer.equals("prompt")) {
				out.setProperty(k, new CredentialRef("prompt", "").toString());
			} else {
				String why = keychainProblem();
				if( why != null ) {
					ctx.stderr.println(command+": "+why+"; nothing was saved");
					return 1;
				}
				CredentialRef base = ConnectionSettings.suggestedKeychainRef(factory.getTypeId(), user, host);
				// (a second secret of the same connection needs its own entry)
				CredentialRef ref = first && k.equalsIgnoreCase("password") ? base
						: new CredentialRef(base.scheme(), base.locator()+"/"+k);
				if( keychainHolds(ctx, ref, props.getProperty(k))
						&& !askYesNo(ctx, "the keychain already holds a different secret as "+ref+"; replace it? [y/N] ")) {
					ctx.stderr.println(command+": nothing was saved");
					return 1;
				}
				toStore.add(new String[] {k, ref.toString(), props.getProperty(k)});
				out.setProperty(k, ref.toString());
			}
			first = false;
		}
		for(String[] s : toStore) {
			char[] secret = s[2].toCharArray();
			try {
				CredentialRef ref = CredentialRef.parse(s[1]).get();
				CredentialPrompts.with(ctx, () -> {
					Credentials.store(ref, secret);
					return null;
				});
			} catch (CredentialException e) {
				ctx.stderr.println(command+": couldn't store "+s[0]+" in the keychain: "+e.getMessage()+"; nothing was saved");
				return 1;
			} finally {
				Arrays.fill(secret, '\0');
			}
		}

		out.setProperty(FACTORY_KEY, factory.getTypeId());
		out.setProperty(PATH_KEY, key);
		if( file != null ) {
			// (a file isn't found by its name, so the name is kept in it)
			out.setProperty(NAME_KEY, name);
		}
		FileSource dir = target.getParentFile();
		if( dir != null && !dir.exists() && !dir.mkdirs()) {
			ctx.stderr.println(command+": can't make the folder "+dir);
			return 1;
		}
		try (OutputStream o = target.getOutputStream()) {
			out.store(o, "A connection saved by fsh: connect "+(file != null ? "-f "+target : name));
		}
		ctx.stdout.println("saved "+key+" as "+(file != null ? name+" in "+target : name));
		return 0;
	}

	/** Why a secret can't be kept in the keychain here, or null if it can. */
	static String keychainProblem() {
		CredentialProvider p = Credentials.get("keychain").orElse(null);
		if( p == null ) {
			return "there is no keychain in this fsh to keep the secret in";
		}
		if( !p.isAvailable()) {
			return "the keychain isn't available here: "+p.unavailableReason();
		}
		if( !p.canStore()) {
			return "the keychain can't store secrets";
		}
		return null;
	}

	/** @return true if the keychain already holds a secret as ref that is not secret (an entry that can't be read counts as none) */
	private static boolean keychainHolds(ShellContext ctx, CredentialRef ref, String secret) {
		char[] held = null;
		try {
			held = CredentialPrompts.with(ctx, () -> Credentials.resolve(ref, null));
			return held != null && !new String(held).equals(secret);
		} catch (Exception e) {
			return false;
		} finally {
			if( held != null ) {
				Arrays.fill(held, '\0');
			}
		}
	}

	private static boolean askYesNo(ShellContext ctx, String prompt) throws IOException {
		ctx.stdout.print(prompt);
		ctx.stdout.flush();
		String line = readLine(ctx);
		if( line == null ) {
			return false;
		}
		line = line.trim().toLowerCase();
		return line.equals("y") || line.equals("yes");
	}

	/** @return "ref" or "prompt", or null at the end of the input */
	private static String askRefOrPrompt(ShellContext ctx, String setting) throws IOException {
		for(int tries = 0; tries < 3; tries++) {
			ctx.stdout.print(setting+" was given as a value. Save as ref (kept in the keychain) or prompt (asked for each time)? [ref/prompt] ");
			ctx.stdout.flush();
			String line = readLine(ctx);
			if( line == null ) {
				return null;
			}
			line = line.trim().toLowerCase();
			if( line.equals("ref") || line.equals("r")) {
				return "ref";
			}
			if( line.equals("prompt") || line.equals("p")) {
				return "prompt";
			}
		}
		return null;
	}

	/** One line from the shell's input, without the line end; null at the end of the input. */
	private static String readLine(ShellContext ctx) throws IOException {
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

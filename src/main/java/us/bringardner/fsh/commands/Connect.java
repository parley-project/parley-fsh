package us.bringardner.fsh.commands;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.browse.SavedConnections.Saved;
import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;

public class Connect extends ShellCommand{
	static String name = "connect";
	static String help = "connect FACTORY [-f FILE] [name=value ...] [-] PATH\n"
			+ "\tconnect NAME [-f FILE] [name=value ...] [-] [PATH]\n"
			+ "\tconnect -f FILE [name=value ...] [-] [PATH]\n"
			+ "\tconnect -l | --list [FACTORY]\n"
			+ "\tconnect -s | -save [/WHERE NAME [-f FILE]]\n"
			+ "\tconnect -s | -save -r | -remove NAME\n"
			+ "\tConnect to a file system at PATH (a path such as /prod), where fsh's file\n"
			+ "\tbuiltins (ls, cp, mv, rm, find, ...) can use it. FACTORY is the file system's id, such as memory,\n"
			+ "\tsftp, ftp or jdbc (jdbc when fsh is built with it).\n"
			+ "\tSettings, applied in order (a later one replaces an earlier one):\n"
			+ "\t-f FILE, -fFILE, -f=FILE   name=value lines from a properties file\n"
			+ "\tname=value                 one setting\n"
			+ "\t-                          one line of name=value settings read from standard input\n"
			+ "\tA secret setting such as password can name its secret instead of holding it: @env:NAME,\n"
			+ "\t@file:PATH, @keychain:SERVICE/ACCOUNT, @keystore:NAME, @prompt: or @cmd:COMMAND (see cred).\n"
			+ "\tOn success it prints \"FACTORY connected as PATH\"; disconnect undoes it.\n"
			+ "\tWith no arguments it lists the shell's connections: PATH -> FILE SYSTEM.\n"
			+ "\t-l, --list                 list the id of every registered file system, one per line\n"
			+ "\t-l, --list FACTORY         show the settings FACTORY connects with, as name=value lines\n"
			+ "\t                           (a connected file system shows its current values; a secret\n"
			+ "\t                           shows as <hidden> when it has a value)\n"
			+ "\tSaved connections:\n"
			+ "\t-s, -save /WHERE NAME      save the connection that is at /WHERE as NAME. Then connect NAME\n"
			+ "\t                           connects it again; settings and a PATH typed after NAME replace the saved ones.\n"
			+ "\t                           A secret given as a value is asked about: ref keeps it in the keychain,\n"
			+ "\t                           prompt asks for it each time; it is never written to the file.\n"
			+ "\t-s, -save /WHERE NAME -f FILE   write it to FILE instead (connect -f FILE connects it)\n"
			+ "\t-s, -save                  list the saved connections: NAME -> FILE SYSTEM PATH\n"
			+ "\t-s, -save -r, -remove NAME remove a saved connection\n"
			+ "\tThey are saved in ~/.parley/fsh/connections, or in the folder the variable FSH_CONNECTIONS\n"
			+ "\t(or the Java property parley.fsh.connections.path) names.\n"
			+ "\tExamples:\n"
			+ "\tconnect memory /mem\n"
			+ "\tconnect sftp host=example.com user=deploy password=@keychain:parley/sftp/deploy@example.com /prod\n"
			+ "\tconnect -save /prod prod        then: connect prod\n"
			+ "\tconnect ftp -f ~/.parley/ftp.properties /ftp";


	public Connect() {
		super(name, help);
	}


	@Override
	public int process(ShellContext ctx) throws IOException {
		if( args.length > 0 ) {
			String first = ""+args[0].getValue(ctx);
			if( first.equals("-l") || first.equals("--list")) {
				if( args.length == 1 ) {
					return list(ctx);
				}
				if( args.length == 2 ) {
					return properties(ctx, ""+args[1].getValue(ctx));
				}
				ctx.stderr.println("usage: connect -l | --list [FACTORY]");
				return 2;
			}
			if( first.equals("-s") || first.equals("-save")) {
				return save(ctx);
			}
		}
		boolean readStdin = false;
		// -f FILE, -fFILE and -f=FILE all become -f=FILE
		List<String> args = new ArrayList<>();
		for(int idx = 0; idx < this.args.length; idx++) {
			String arg = ""+this.args[idx].getValue(ctx);
			if( arg.equals("-f")) {
				if( idx+1 >= this.args.length ) {
					ctx.stderr.println(name+": -f needs a properties file");
					return 2;
				}
				args.add("-f="+this.args[++idx].getValue(ctx));
			} else if( arg.startsWith("-f") && !arg.startsWith("-f=")) {
				args.add("-f="+arg.substring(2));
			} else if( arg.equals("-")) {
				readStdin = true;
			} else {
				args.add(arg);
			}
		}
		if( args.isEmpty() && !readStdin ) {
			// the shell's connections (as mount with no arguments lists a system's mounts)
			for(java.util.Map.Entry<String, FileSource> e : ctx.console.connections().entrySet()) {
				ctx.stdout.println(e.getKey()+" -> "+us.bringardner.fsh.Console.describeConnection(e.getValue()));
			}
			return 0;
		}

		// What is connected, and where: the file system and the path come from the command
		// (connect FACTORY ... PATH), from a saved connection (connect NAME ...) or from a
		// file (connect -f FILE ...); the settings then follow in order, the later replacing the earlier.
		String fid;
		String at;
		Properties saved = new Properties();
		String savedPath = null;
		String head = args.isEmpty() ? null : args.get(0);
		if( head != null && !head.startsWith("-f=") && !isSetting(head) && !isPath(head)) {
			// (a saved connection can't have the id of a file system as its name, so there's no doubt which is meant)
			Saved s = FileSourceFactory.getFileSourceFactory(head) != null ? null : SavedConnections.find(ctx, head);
			if( s != null ) {
				// connect NAME [settings] [PATH]
				args.remove(0);
				fid = s.factory;
				saved = s.settings;
				savedPath = s.path;
				at = null;
			} else {
				// connect FACTORY [settings] PATH
				if( args.size() < 2 ) {
					ctx.stderr.println("usage: "+help.split("\n", 2)[0]);
					return 2;
				}
				fid = args.remove(0);
				at = args.remove(args.size()-1).trim();
				if( !isPathOrBad(at)) {
					ctx.stderr.println(name+": PATH must be a path such as /prod (or C:/prod on Windows), not '"+at+"'");
					return 2;
				}
			}
		} else {
			// connect -f FILE ...: the file says which file system
			fid = null;
			at = null;
			for(String arg : args) {
				if( arg.startsWith("-f=")) {
					Saved s = readSettingsFile(ctx, arg.substring(3).trim());
					fid = s.factory;
					if( s.path != null ) {
						savedPath = s.path;
					}
				}
			}
			if( fid == null ) {
				ctx.stderr.println("usage: "+help.split("\n", 2)[0]);
				return 2;
			}
		}
		if( at == null ) {
			// a path typed last replaces the one that was saved
			if( !args.isEmpty() && isPath(args.get(args.size()-1))) {
				at = args.remove(args.size()-1).trim();
			} else {
				at = savedPath;
			}
			if( at == null ) {
				ctx.stderr.println(name+": there is no PATH to connect at: type one, such as /prod");
				return 2;
			}
			if( !isPathOrBad(at)) {
				ctx.stderr.println(name+": PATH must be a path such as /prod (or C:/prod on Windows), not '"+at+"'");
				return 2;
			}
		}
		if( ctx.console.isHosted() && ctx.console.hostedSettings().blocks(fid)) {
			// (the server's own disk: see HostedSettings)
			ctx.stderr.println(name+": the file system '"+fid+"' isn't available in this shell");
			return 1;
		}
		FileSourceFactory factory = FileSourceFactory.getFileSourceFactory(fid);
		if( factory == null ) {
			ctx.stderr.println(name+": unknown file system '"+fid+"'; the known ones are "
					+String.join(", ", FileSourceFactory.getRegisterdFactories()));
			return 1;
		}
		if( factory.isConnected()) {
			ctx.stderr.println(name+": "+fid+" is already connected");
			return 1;
		}
		Properties props = factory.getConnectProperties();
		if( props == null || props.isEmpty()) {
			ctx.stderr.println(name+": "+fid+" has no connection settings, so it can't be connected");
			return 1;
		}
		if( ctx.console.isHosted()) {
			// (a connection saved here kept the path of this shell's own known_hosts: it is set again below)
			saved.remove("knownHosts");
		}
		props.putAll(saved);
		for(String arg : args) {
			processArg(ctx, arg, props);
		}
		if( readStdin ) {
			String line = readLine(ctx.stdin);
			if( line != null && !line.isBlank()) {
				// (name=value settings separated by any white space)
				for(String arg : line.trim().split("\\s+")) {
					processArg(ctx, arg, props);
				}
			}
		}
		if( ctx.console.isHosted()) {
			java.util.Set<String> own = ownFiles(ctx, props);
			String why = hostedProblem(props, own);
			if( why != null ) {
				ctx.stderr.println(name+": "+why);
				return 1;
			}
			// (a server's host keys are checked against this shell's own known_hosts: see trust-host)
			FileSource folder = ctx.console.hostedSettings().privateFolder();
			if( folder != null && props.containsKey("knownHosts") ) {
				try {
					// (the setting is the FileSource itself: its file system need not be the server's disk)
					props.put("knownHosts", folder.getChild(".ssh").getChild("known_hosts"));
				} catch (IOException e) {
					ctx.stderr.println(name+": "+e.getMessage());
					return 1;
				}
			}
		}
		// a setting may name its secret by reference (password=@keychain:...); @prompt: asks on
		// this shell's terminal
		boolean connected;
		try {
			connected = CredentialPrompts.with(ctx, () -> factory.connect(props));
		} catch (IOException e) {
			hintTrustHost(ctx, props, e.getMessage());
			throw e;
		}
		if( !connected ) {
			ctx.stderr.println(name+": "+fid+" could not connect");
			hintTrustHost(ctx, props, null);
			return 1;
		}
		FileSource[] roots = factory.listRoots();
		String problem = null;
		if( roots == null || roots.length != 1 ) {
			problem = fid+" has "+(roots == null ? 0 : roots.length)+" roots; it can be connected only with one";
		} else if( !ctx.console.connectAt(roots[0], at)) {
			problem = "can't connect "+fid+" at "+at+" (is something already connected there?)";
		}
		if( problem != null ) {
			// (don't leave a connection open that nothing can use)
			try {
				factory.disConnect();
			} catch (IOException e) {
				// connecting it failing is what matters
			}
			ctx.stderr.println(name+": "+problem);
			return 1;
		}
		ctx.stdout.println(factory.getTypeId()+" connected as "+at);
		return 0;
	}

	/**
	 * A hosted shell's SFTP connection refused for the server's host key: the message names a file of the
	 * server and ssh-keyscan; the shell's way is trust-host.
	 */
	private void hintTrustHost(ShellContext ctx, Properties props, String message) {
		if( ctx.console.isHosted() && props.containsKey("knownHosts") && props.getProperty("host") != null
				&& (message == null || message.contains("host key")) ) {
			String port = props.getProperty("port");
			ctx.stderr.println(name+": if the server's host key isn't trusted yet, trust it with: trust-host "+props.getProperty("host")
					+(port == null || port.isBlank() ? "" : " "+port));
		}
	}

	/** settings that name a file or folder of the system (a key file, a trust store) */
	private static final java.util.regex.Pattern LOCAL_SETTING = java.util.regex.Pattern.compile(
			"(?i).*(file|knownhosts|keystore|truststore|path|dir|folder).*");

	/**
	 * Why a hosted shell can't connect with these settings, or null: they name a file of the
	 * server, or a secret kept on it (@file:, @env:, @keychain: ...); only @prompt: is the
	 * person's own.
	 */
	public static String hostedProblem(Properties props) {
		return hostedProblem(props, java.util.Collections.emptySet());
	}

	/**
	 * A setting that names a key file (a name with "file" in it, except the known_hosts: see
	 * trust-host) is a file of the person's own folder, which is the shell's /; it's replaced by
	 * its path on the server. A path that leaves the folder isn't replaced, and stays refused.
	 *
	 * @return the settings that were replaced
	 */
	public static java.util.Set<String> ownFiles(ShellContext ctx, Properties props) {
		java.util.Set<String> ret = new java.util.HashSet<>();
		FileSource folder = ctx.console.hostedSettings().privateFolder();
		if( folder == null ) {
			return ret;
		}
		for(String key : props.stringPropertyNames()) {
			String value = props.getProperty(key);
			if( value == null || value.isBlank() || value.startsWith("@") || key.equalsIgnoreCase("knownHosts")
					|| !key.toLowerCase(java.util.Locale.ROOT).contains("file") ) {
				continue;
			}
			try {
				FileSource own = ownFile(folder, value.trim());
				if( own != null ) {
					// (the setting is the FileSource itself)
					props.put(key, own);
					ret.add(key);
				}
			} catch (IOException e) {
				// not replaced: refused below
			}
		}
		return ret;
	}

	/**
	 * The file in the folder that a setting names: ~/x, /x or x below the folder, or the path the folder's
	 * own file already has (as a saved connection holds it). Null when it is not inside the folder (.. and links
	 * are followed first).
	 */
	static FileSource ownFile(FileSource folder, String name) throws IOException {
		// (paths of the folder's own file system: a confined folder's canonical path is the server's real one)
		String base = slashes(folder.getAbsolutePath());
		String prefix = base.endsWith("/") ? base : base+"/";
		// (~/x is x in the folder)
		String rel = name.equals("~") ? "" : name.startsWith("~/") ? name.substring(2) : name;
		if( rel.startsWith("/") && !rel.startsWith(prefix)) {
			// (an absolute path outside the folder is not one of its files)
			return null;
		}
		String path = rel.startsWith("/") ? rel : prefix+rel;
		java.util.ArrayList<String> parts = new java.util.ArrayList<>();
		for(String part : path.split("/")) {
			if( part.isEmpty() || part.equals(".")) {
				continue;
			}
			if( part.equals("..")) {
				if( parts.isEmpty()) {
					return null;
				}
				parts.remove(parts.size()-1);
			} else {
				parts.add(part);
			}
		}
		String clean = "/"+String.join("/", parts);
		return clean.startsWith(prefix) ? folder.getFileSourceFactory().createFileSource(clean) : null;
	}

	private static String slashes(String path) {
		return path.replace('\\', '/');
	}

	private static String hostedProblem(Properties props, java.util.Set<String> own) {
		for(String key : props.stringPropertyNames()) {
			String value = props.getProperty(key);
			if( value != null && value.startsWith("@") && !value.startsWith("@prompt:")) {
				return key+": a reference to a secret of the server isn't available in this shell (type the value, or use @prompt:)";
			}
			if( !own.contains(key) && LOCAL_SETTING.matcher(key).matches() && value != null && !value.isBlank()) {
				return key+": files of the server aren't available in this shell";
			}
		}
		return null;
	}

	/** name=value: a setting (a path never starts with a name and an '='). */
	private static boolean isSetting(String arg) {
		return arg.indexOf('=') > 0 && arg.charAt(0) != '/';
	}

	/** A path such as /prod, or C:/prod on Windows (not checked beyond that). */
	private static boolean isPath(String arg) {
		return !isSetting(arg) && !arg.startsWith("-f=") && (arg.startsWith("/") || us.bringardner.parley.files.tree.VirtualFileSourceFactory.isDrivePath(arg));
	}

	/** False for what can't be connected at: not a path, or the root. */
	private static boolean isPathOrBad(String at) {
		return (at.startsWith("/") || us.bringardner.parley.files.tree.VirtualFileSourceFactory.isDrivePath(at)) && !at.equals("/");
	}

	/**
	 * connect -save [/WHERE NAME [-f FILE]] and connect -save -remove NAME (-s and -r too): the
	 * saved connections.
	 */
	private int save(ShellContext ctx) throws IOException {
		List<String> rest = new ArrayList<>();
		String file = null;
		for(int idx = 1; idx < this.args.length; idx++) {
			String arg = ""+this.args[idx].getValue(ctx);
			if( arg.equals("-f")) {
				if( idx+1 >= this.args.length ) {
					ctx.stderr.println(name+": -f needs a file to save the connection in");
					return 2;
				}
				file = ""+this.args[++idx].getValue(ctx);
			} else if( arg.startsWith("-f=")) {
				file = arg.substring(3);
			} else if( arg.startsWith("-f") && arg.length() > 2 ) {
				file = arg.substring(2);
			} else {
				rest.add(arg);
			}
		}
		if( rest.isEmpty() && file == null ) {
			return SavedConnections.list(ctx, name);
		}
		if( !rest.isEmpty() && (rest.get(0).equals("-r") || rest.get(0).equals("-remove"))) {
			if( rest.size() != 2 || file != null ) {
				ctx.stderr.println("usage: connect -s | -save -r | -remove NAME");
				return 2;
			}
			return SavedConnections.remove(ctx, name, rest.get(1));
		}
		if( rest.size() != 2 ) {
			ctx.stderr.println("usage: connect -s | -save /WHERE NAME [-f FILE]");
			return 2;
		}
		FileSource target = null;
		if( file != null ) {
			List<FileSource> files = getFiles(ctx, file.trim());
			if( files == null || files.size() != 1 ) {
				ctx.stderr.println(name+": -f needs one file to save the connection in: "+file);
				return 2;
			}
			target = files.get(0);
		}
		return SavedConnections.save(ctx, name, rest.get(0), rest.get(1), target);
	}

	/** The settings file named by -f FILE, read for the file system and path it says. */
	private Saved readSettingsFile(ShellContext ctx, String fileName) throws IOException {
		Properties all = loadSettingsFile(ctx, fileName);
		String factory = all.getProperty(SavedConnections.FACTORY_KEY);
		String path = all.getProperty(SavedConnections.PATH_KEY);
		return new Saved(fileName, factory == null || factory.isBlank() ? null : factory.trim(),
				path == null || path.isBlank() ? null : path.trim(), SavedConnections.settingsOf(all));
	}

	private Properties loadSettingsFile(ShellContext ctx, String fileName) throws IOException {
		List<FileSource> files = getFiles(ctx, fileName);
		if( files==null || files.size() == 0 ) {
			throw new IOException("No property file after evaluating "+fileName);
		}
		if( files.size() > 1 ) {
			throw new IOException("Too many property files after evaluating  "+fileName);
		}

		FileSource file = files.remove(0);
		if( !file.exists() || file.length() <=0 ) {
			throw new IOException("can't load settings: "+file+" doesn't exist or is empty");
		}
		Properties ret = new Properties();
		InputStream pin = file.getInputStream();
		try {
			ret.load(pin);
		} finally {
			pin.close();
		}
		return ret;
	}

	/** The id of every registered FileSourceFactory, one per line. */
	private int list(ShellContext ctx) {
		String[] ids = FileSourceFactory.getRegisterdFactories();
		java.util.Arrays.sort(ids, String.CASE_INSENSITIVE_ORDER);
		for(String id : ids) {
			ctx.stdout.println(id);
		}
		return 0;
	}

	/** The settings a factory connects with, as name=value lines (secrets hidden). */
	private int properties(ShellContext ctx, String fid) {
		FileSourceFactory factory = FileSourceFactory.getFileSourceFactory(fid);
		if( factory == null ) {
			ctx.stderr.println(name+": unknown file system '"+fid+"'; the known ones are "
					+String.join(", ", FileSourceFactory.getRegisterdFactories()));
			return 1;
		}
		Properties props = factory.getConnectProperties();
		if( props == null || props.isEmpty()) {
			ctx.stderr.println(name+": "+fid+" has no connection settings");
			return 1;
		}
		List<String> names = new ArrayList<>(props.stringPropertyNames());
		names.sort(String.CASE_INSENSITIVE_ORDER);
		for(String key : names) {
			String value = props.getProperty(key);
			if( !value.isEmpty() && factory.isSecretProperty(key)) {
				value = "<hidden>";
			}
			ctx.stdout.println(key+"="+value);
		}
		return 0;
	}

	private void processArg(ShellContext ctx,String arg, Properties props) throws IOException {
		if( arg.startsWith("-f=")) {
			String fileName=arg.substring(3).trim();
			// (the file system and the path a saved file names are not settings)
			props.putAll(SavedConnections.settingsOf(loadSettingsFile(ctx, fileName)));
		} else {
			// limit 2: a value (a generated password, a JDBC url) may itself contain '='
			String  [] parts=arg.split("=",2);
			if( parts.length != 2 || parts[0].isBlank()) {
				// only the name: the value may be a password
				throw new IOException("Invalid arg (expected name=value): "+parts[0]);
			}
			props.setProperty(parts[0].trim(), parts[1].trim());
		}

	}


}

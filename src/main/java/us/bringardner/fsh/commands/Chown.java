package us.bringardner.fsh.commands;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;

import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceGroup;
import us.bringardner.parley.files.FileSourceUser;
import us.bringardner.parley.files.tree.LocalFiles;

/**
 * chown and chgrp, modeled on the GNU ones, for local files and for files of a connected file system (sftp, ...),
 * where a name is looked up in the passwd and group files of that file system, as the system's own would do it
 * (a number is used as it is). Changing the owner is allowed only to the superuser there: sudo chown ... reaches
 * the files with the rights of an elevated connection.
 */
public class Chown extends ShellCommand {

	static String chownHelp = "chown [-Rvc] OWNER[:GROUP] FILE...\n"
			+ "\tChange the owner (and, after a colon, the group) of each FILE. OWNER and GROUP are names or numbers;\n"
			+ "\tOWNER: also sets the group, :GROUP only the group. On a connected file system the names are looked up in\n"
			+ "\tits /etc/passwd and /etc/group.\n"
			+ "\t-R, --recursive   change the files under the directories too\n"
			+ "\t-v, --verbose     say what is done to every file\n"
			+ "\t-c, --changes     like -v but only when something changes";
	static String chgrpHelp = "chgrp [-Rvc] GROUP FILE...\n"
			+ "\tChange the group of each FILE; GROUP is a name or a number (see chown).\n"
			+ "\t-R, --recursive   change the files under the directories too\n"
			+ "\t-v, --verbose     say what is done to every file\n"
			+ "\t-c, --changes     like -v but only when something changes";

	private final boolean group;

	public Chown() {
		this(false);
	}

	protected Chown(boolean group) {
		super(group ? "chgrp" : "chown", group ? chgrpHelp : chownHelp);
		this.group = group;
	}

	@Override
	public int process(ShellContext ctx) throws IOException {
		String cmd = getName();
		Args a = Args.parse(ctx, args, "Rvcf", "", false, "recursive:R", "verbose:v", "changes:c", "silent:f", "quiet:f");
		if( a.error != null ) {
			return a.fail(ctx, cmd);
		}
		if( a.operands.size() < 2 ) {
			ctx.stderr.println(cmd+": missing operand"+(a.operands.isEmpty() ? "" : " after '"+a.operands.get(0)+"'"));
			return 1;
		}
		String spec = a.operands.get(0);
		String owner = null;
		String grp = null;
		if( group ) {
			grp = spec;
		} else {
			int colon = spec.indexOf(':');
			if( colon < 0 ) {
				colon = spec.indexOf('.');
			}
			owner = colon < 0 ? spec : spec.substring(0, colon);
			if( colon >= 0 ) {
				grp = spec.substring(colon+1);
				if( grp.isEmpty()) {
					// OWNER: sets the group to the owner's login group, which is not known here
					ctx.stderr.println(cmd+": invalid spec: '"+spec+"'");
					return 1;
				}
			}
			if( owner.isEmpty()) {
				owner = null;
			}
		}
		if( owner == null && grp == null ) {
			ctx.stderr.println(cmd+": invalid spec: '"+spec+"'");
			return 1;
		}
		int ret = 0;
		for (String p : a.operands.subList(1, a.operands.size())) {
			FileSource f = ctx.console.createFileSource(p);
			if( !f.exists()) {
				if( !a.has('f')) {
					ctx.stderr.println(cmd+": cannot access '"+p+"': No such file or directory");
				}
				ret = 1;
				continue;
			}
			ret = Math.max(ret, apply(ctx, a, f, p, owner, grp));
		}
		return ret;
	}

	private int apply(ShellContext ctx, Args a, FileSource f, String label, String owner, String grp) throws IOException {
		String cmd = getName();
		int ret = 0;
		try {
			boolean changed = LocalFiles.isLocal(f) ? applyLocal(f, owner, grp) : applyConnected(f, owner, grp);
			if( a.has('v') || (a.has('c') && changed)) {
				ctx.stdout.println((changed ? "changed" : "ownership of '"+label+"' retained")+(changed ? " ownership of '"+label+"' to "+spec(owner, grp) : ""));
			}
		} catch (IOException | RuntimeException e) {
			ctx.stderr.println(cmd+": changing ownership of '"+label+"': "+(e instanceof java.nio.file.AccessDeniedException ? "Operation not permitted" : e.getMessage()));
			ret = 1;
		}
		if( a.has('R') && f.isDirectory()) {
			FileSource [] kids = f.listFiles();
			if( kids != null ) {
				for (FileSource k : kids) {
					ret = Math.max(ret, apply(ctx, a, k, label+"/"+k.getName(), owner, grp));
				}
			}
		}
		return ret;
	}

	private static String spec(String owner, String grp) {
		return (owner == null ? "" : owner)+(grp == null ? "" : ":"+grp);
	}

	private boolean applyLocal(FileSource f, String owner, String grp) throws IOException {
		Path path = LocalFiles.of(f).toPath();
		PosixFileAttributeView v = Files.getFileAttributeView(path, PosixFileAttributeView.class);
		if( v == null ) {
			throw new IOException("not supported on this file system");
		}
		UserPrincipalLookupService lookup = path.getFileSystem().getUserPrincipalLookupService();
		boolean changed = false;
		if( owner != null ) {
			UserPrincipal u = lookup.lookupPrincipalByName(owner);
			if( !u.equals(v.readAttributes().owner())) {
				v.setOwner(u);
				changed = true;
			}
		}
		if( grp != null ) {
			GroupPrincipal g = lookup.lookupPrincipalByGroupName(grp);
			if( !g.equals(v.readAttributes().group())) {
				v.setGroup(g);
				changed = true;
			}
		}
		return changed;
	}

	private boolean applyConnected(FileSource f, String owner, String grp) throws IOException {
		boolean changed = false;
		if( owner != null ) {
			int uid = id(f, "/etc/passwd", owner, "user");
			UserPrincipal now = f.getOwner();
			if( now instanceof FileSourceUser && ((FileSourceUser) now).getId() == uid ) {
				// (already)
			} else if( !f.setOwner(new FileSourceUser(uid, owner))) {
				throw new java.nio.file.AccessDeniedException(f.getAbsolutePath());
			} else {
				changed = true;
			}
		}
		if( grp != null ) {
			int gid = id(f, "/etc/group", grp, "group");
			GroupPrincipal now = f.getGroup();
			if( now instanceof FileSourceGroup && ((FileSourceGroup) now).getId() == gid ) {
				// (already)
			} else if( !f.setGroup(new FileSourceGroup(gid, grp))) {
				throw new java.nio.file.AccessDeniedException(f.getAbsolutePath());
			} else {
				changed = true;
			}
		}
		return changed;
	}

	/** the number for a user or group name of a file system: the name itself if it is a number, else its passwd or group line */
	static int id(FileSource on, String file, String name, String what) throws IOException {
		if( name.matches("[0-9]+")) {
			return Integer.parseInt(name);
		}
		FileSource list = on.getFileSourceFactory().createFileSource(file);
		if( list.exists()) {
			try (BufferedReader in = new BufferedReader(new InputStreamReader(list.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while( (line = in.readLine()) != null ) {
					String[] cols = line.split(":", -1);
					if( cols.length > 2 && cols[0].equals(name) && cols[2].matches("[0-9]+")) {
						return Integer.parseInt(cols[2]);
					}
				}
			}
		}
		throw new IOException("invalid "+what+": '"+name+"'");
	}
}

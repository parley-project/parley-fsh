package us.bringardner.fsh.commands;

import java.io.IOException;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.UserPrincipal;

import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceGroup;
import us.bringardner.parley.files.FileSourceUser;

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
			boolean changed = applyNames(f, owner, grp);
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

	/**
	 * The file source is given the name (a number counts as the name too) and the file system settles who that is: a
	 * local file through the operating system, a server through its own users and groups.
	 */
	private boolean applyNames(FileSource f, String owner, String grp) throws IOException {
		boolean changed = false;
		if( owner != null ) {
			UserPrincipal now = f.getOwner();
			if( now != null && (owner.equals(now.getName()) || now instanceof FileSourceUser && owner.equals(""+((FileSourceUser) now).getId()))) {
				// (already)
			} else if( !f.setOwner(new FileSourceUser(owner.matches("[0-9]+") ? Integer.parseInt(owner) : -1, owner)) ) {
				throw new java.nio.file.AccessDeniedException(f.getAbsolutePath());
			} else {
				changed = true;
			}
		}
		if( grp != null ) {
			GroupPrincipal now = f.getGroup();
			if( now != null && (grp.equals(now.getName()) || now instanceof FileSourceGroup && grp.equals(""+((FileSourceGroup) now).getId()))) {
				// (already)
			} else if( !f.setGroup(new FileSourceGroup(grp.matches("[0-9]+") ? Integer.parseInt(grp) : -1, grp)) ) {
				throw new java.nio.file.AccessDeniedException(f.getAbsolutePath());
			} else {
				changed = true;
			}
		}
		return changed;
	}
}

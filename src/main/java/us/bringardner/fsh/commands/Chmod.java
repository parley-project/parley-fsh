package us.bringardner.fsh.commands;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.tree.LocalFiles;

/**
 * chmod, modeled on the GNU chmod, for local files and for files of a connected file system (the nine permission
 * bits; sudo chmod ... changes them with the rights of an elevated connection). Where the file system has no Unix permissions
 * (Windows) the write bit of the owner sets whether the file is read only, and the execute bit
 * whether it can be executed.
 */
public class Chmod extends ShellCommand{
	static String name = "chmod";
	static String help = "chmod [-Rv] MODE FILE...\n"
			+ "\tChange the permissions of each FILE (the nine permission bits on a connected file system).\n"
			+ "\tMODE is octal (755) or symbolic: [ugoa]*([-+=]([rwxXst]*|[ugo]))+ as in u+x,go-w or a=r.\n"
			+ "\t-R, --recursive   change the files under the directories too\n"
			+ "\t-v, --verbose     say what is done to every file\n"
			+ "\t-c, --changes     like -v but only when something changes";

	public Chmod() {
		super(name, help);
	}

	@Override
	public int process(ShellContext ctx) throws IOException {
		// (-w and -x are modes, not options)
		Args a = Args.parse(ctx, args, "Rvcf", "", "-[ugoa]*[-+=]?[rwxXst]+", "recursive:R", "verbose:v", "changes:c", "silent:f", "quiet:f");
		if( a.error != null ) {
			return a.fail(ctx, name);
		}
		if( a.operands.size() < 2 ) {
			ctx.stderr.println("chmod: missing operand"+(a.operands.isEmpty() ? "" : " after '"+a.operands.get(0)+"'"));
			return 1;
		}
		String mode = a.operands.get(0);
		int ret = 0;
		for (String p : a.operands.subList(1, a.operands.size())) {
			FileSource f = ctx.console.createFileSource(p);
			if( !f.exists()) {
				if( !a.has('f')) {
					ctx.stderr.println("chmod: cannot access '"+p+"': No such file or directory");
				}
				ret = 1;
				continue;
			}
			ret = Math.max(ret, apply(ctx, a, f, p, mode));
		}
		return ret;
	}

	private int apply(ShellContext ctx, Args a, FileSource f, String label, String mode) throws IOException {
		int ret = LocalFiles.isLocal(f) ? applyLocal(ctx, a, f, label, mode) : applyConnected(ctx, a, f, label, mode);
		if( a.has('R') && f.isDirectory()) {
			FileSource [] kids = f.listFiles();
			if( kids != null ) {
				for (FileSource k : kids) {
					ret = Math.max(ret, apply(ctx, a, k, label+"/"+k.getName(), mode));
				}
			}
		}
		return ret;
	}

	/**
	 * A file of a connected file system (sftp, ...): the nine permission bits, one by one through the file source
	 * (setuid, setgid and sticky can't be set there). Under sudo the file source is the elevated one.
	 */
	private int applyConnected(ShellContext ctx, Args a, FileSource f, String label, String mode) throws IOException {
		int current = modeOf(f);
		int bits;
		if( mode.matches("[0-7]{1,4}")) {
			bits = Integer.parseInt(mode, 8) & 07777;
		} else {
			bits = Umask.parse(ctx, mode, current);
			if( bits < 0 ) {
				ctx.stderr.println("chmod: invalid mode: '"+mode+"'");
				return 1;
			}
		}
		if( (bits & 07000) != 0 ) {
			ctx.stderr.println("chmod: changing permissions of '"+label+"': setuid, setgid and sticky bits can't be set on a connected file system");
			return 1;
		}
		boolean ok = setBits(f, bits, current);
		if( !ok ) {
			ctx.stderr.println("chmod: changing permissions of '"+label+"': Operation not permitted");
			return 1;
		}
		if( a.has('v') || (a.has('c') && bits != current)) {
			ctx.stdout.println("mode of '"+label+"' "+(bits == current ? "retained as " : "changed from "+String.format("%04o", current)+" to ")+String.format("%04o", bits));
		}
		return 0;
	}

	/** The nine permission bits of a file of any file system (rwxrwxrwx as an octal number), as its file source says them. */
	public static int modeOf(FileSource f) throws IOException {
		return (f.canOwnerRead() ? 0400 : 0) | (f.canOwnerWrite() ? 0200 : 0) | (f.canOwnerExecute() ? 0100 : 0)
				| (f.canGroupRead() ? 040 : 0) | (f.canGroupWrite() ? 020 : 0) | (f.canGroupExecute() ? 010 : 0)
				| (f.canOtherRead() ? 04 : 0) | (f.canOtherWrite() ? 02 : 0) | (f.canOtherExecute() ? 01 : 0);
	}

	/**
	 * Sets the nine permission bits of a file of any file system, one bit at a time through its file source (only
	 * the bits that differ from current are changed).
	 *
	 * @return false if the file system refused one
	 */
	public static boolean setBits(FileSource f, int bits, int current) throws IOException {
		boolean ok = true;
		int differ = bits ^ current;
		if( (differ & 0400) != 0 ) ok &= f.setOwnerReadable((bits & 0400) != 0);
		if( (differ & 0200) != 0 ) ok &= f.setOwnerWritable((bits & 0200) != 0);
		if( (differ & 0100) != 0 ) ok &= f.setOwnerExecutable((bits & 0100) != 0);
		if( (differ & 040) != 0 ) ok &= f.setGroupReadable((bits & 040) != 0);
		if( (differ & 020) != 0 ) ok &= f.setGroupWritable((bits & 020) != 0);
		if( (differ & 010) != 0 ) ok &= f.setGroupExecutable((bits & 010) != 0);
		if( (differ & 04) != 0 ) ok &= f.setOtherReadable((bits & 04) != 0);
		if( (differ & 02) != 0 ) ok &= f.setOtherWritable((bits & 02) != 0);
		if( (differ & 01) != 0 ) ok &= f.setOtherExecutable((bits & 01) != 0);
		return ok;
	}

	private int applyLocal(ShellContext ctx, Args a, FileSource f, String label, String mode) throws IOException {
		int ret = 0;
		File file = LocalFiles.of(f);
		Path path = file.toPath();
		int current = current(file, path);
		int bits;
		if( mode.matches("[0-7]{1,4}")) {
			bits = Integer.parseInt(mode, 8) & 07777;
		} else {
			bits = Umask.parse(ctx, mode, current);
			if( bits < 0 ) {
				ctx.stderr.println("chmod: invalid mode: '"+mode+"'");
				return 1;
			}
		}
		try {
			try {
				Files.setPosixFilePermissions(path, Mkdir.permissions(bits));
			} catch (UnsupportedOperationException e) {
				file.setWritable((bits & 0200) != 0, true);
				file.setExecutable((bits & 0100) != 0, true);
				file.setReadable((bits & 0400) != 0, true);
			}
			if( a.has('v') || (a.has('c') && bits != current)) {
				ctx.stdout.println("mode of '"+label+"' "+(bits == current ? "retained as " : "changed from "+String.format("%04o", current)+" to ")+String.format("%04o", bits));
			}
		} catch (IOException e) {
			ctx.stderr.println("chmod: changing permissions of '"+label+"': "+e.getMessage());
			ret = 1;
		}
		return ret;
	}

	private static int current(File file, Path path) {
		try {
			Set<PosixFilePermission> ps = Files.getPosixFilePermissions(path);
			int bits = 0;
			for (PosixFilePermission p : ps) {
				bits |= 0400 >> p.ordinal();
			}
			return bits;
		} catch (UnsupportedOperationException | IOException e) {
			return (file.canRead() ? 0444 : 0) | (file.canWrite() ? 0222 : 0) | (file.canExecute() ? 0111 : 0);
		}
	}
}

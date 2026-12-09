package us.bringardner.fsh.commands;

import java.io.IOException;
import java.security.PublicKey;

import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.ssh.SshFiles;
import us.bringardner.parley.ssh.algorithms.SshPublicKeys;
import us.bringardner.parley.ssh.client.IHostKeyVerifier;
import us.bringardner.parley.ssh.client.KnownHosts;
import us.bringardner.parley.ssh.client.SshClient;

/**
 * trust-host: fetch an SSH server's host key, show its fingerprint and, when the user agrees, add it
 * to the known_hosts file that <code>connect sftp</code> checks (as OpenSSH does on a first connect).
 */
public class TrustHost extends ShellCommand {
	static String name = "trust-host";
	static String help = "trust-host HOST [PORT]\n"
			+ "\tFetch the SSH server's host key, show its fingerprint and ask whether to trust it: if you\n"
			+ "\tanswer yes the key is added to your known_hosts file, so that connect sftp accepts the server.\n"
			+ "\tCompare the fingerprint with one you got another way before you answer yes. A key that differs\n"
			+ "\tfrom the one already trusted is never replaced.";

	public TrustHost() {
		super(name, help);
	}

	@Override
	public int process(ShellContext ctx) throws IOException {
		Args a = Args.parse(ctx, args, "", "", false);
		if( a.error != null ) {
			return a.fail(ctx, name);
		}
		if( a.operands.isEmpty() || a.operands.size() > 2 ) {
			ctx.stderr.println("usage: "+name+" HOST [PORT]");
			return 2;
		}
		String host = a.operands.get(0);
		int port = 22;
		if( a.operands.size() == 2 ) {
			try {
				port = Integer.parseInt(a.operands.get(1));
			} catch (NumberFormatException e) {
				port = -1;
			}
			if( port <= 0 || port > 65535 ) {
				ctx.stderr.println(name+": '"+a.operands.get(1)+"' isn't a port");
				return 2;
			}
		}
		try {
			return trust(ctx, host, port);
		} catch (NoClassDefFoundError e) {
			ctx.stderr.println(name+": the parley-ssh library isn't installed");
			return 1;
		}
	}

	/** where the keys are kept: the shell's own file when it is hosted, else ~/.ssh/known_hosts */
	static String knownHostsFile(ShellContext ctx) {
		String hosted = ctx.console.isHosted() ? ctx.console.hostedSettings().knownHostsFile() : null;
		return hosted != null ? hosted : System.getProperty("user.home")+"/.ssh/known_hosts";
	}

	private int trust(ShellContext ctx, String host, int port) throws IOException {
		PublicKey[] seen = new PublicKey[1];
		SshClient client = new SshClient();
		try {
			client.setConnectTimeout(15000);
			// (take the key, and refuse it: nothing is sent to the server)
			client.setHostKeyVerifier(new IHostKeyVerifier() {
				@Override
				public boolean verify(String h, int p, PublicKey key) {
					seen[0] = key;
					return false;
				}
			});
			try {
				client.connectAndWait(host, port).close();
			} catch (IOException | RuntimeException e) {
				if( seen[0] == null ) {
					ctx.stderr.println(name+": can't reach "+host+":"+port+": "+e.getMessage());
					return 1;
				}
				// (refusing the key ends the connection: that is expected)
			}
		} finally {
			client.close();
		}
		if( seen[0] == null ) {
			ctx.stderr.println(name+": "+host+":"+port+" didn't offer a host key");
			return 1;
		}
		PublicKey key = seen[0];
		String file = knownHostsFile(ctx);
		FileSource known = SshFiles.local(file);
		KnownHosts hosts = new KnownHosts(known);
		String fingerprint = SshPublicKeys.fingerprint(key);
		String type = SshPublicKeys.toOpenSsh(key).split(" ")[0];
		switch (hosts.check(host, port, key)) {
		case TRUSTED:
			ctx.stdout.println(host+":"+port+" is already trusted ("+type+" "+fingerprint+")");
			return 0;
		case CHANGED:
			ctx.stderr.println(name+": WARNING: the key of "+host+":"+port+" is not the one you trusted before.");
			ctx.stderr.println("\tIt is now "+type+" "+fingerprint+". The server may have been replaced, or someone may be");
			ctx.stderr.println("\tpretending to be it. Nothing was changed; ask the server's owner, then edit the known_hosts file.");
			return 1;
		case REVOKED:
			ctx.stderr.println(name+": the key of "+host+":"+port+" is revoked ("+type+" "+fingerprint+")");
			return 1;
		default:
			break;
		}
		ctx.stdout.println(host+":"+port+" offers the key "+type+" "+fingerprint);
		ctx.stdout.println("Compare it with the server's own fingerprint before you trust it.");
		String answer = promptAndGetReponse(ctx, "Trust this key? (yes/no) ");
		ctx.stdout.flush();
		if( answer == null || !answer.trim().equalsIgnoreCase("yes") ) {
			ctx.stdout.println("not trusted");
			return 1;
		}
		hosts.setHashNewHosts(false);
		hosts.add(host, port, key);
		ctx.stdout.println(host+":"+port+" is trusted now");
		return 0;
	}
}

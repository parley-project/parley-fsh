package us.bringardner.fsh.test;

import java.util.Properties;

import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/**
 * A memory file system that, like sftp, has a user, a host and a password among its connect
 * settings (plain memory has none). For tests of saved connections; registered in
 * META-INF/services.
 */
public class SecretMemoryFileSourceFactory extends MemoryFileSourceFactory {

	private static final long serialVersionUID = 1L;
	private static final String[] KEYS = {"user", "host", "password"};

	private final Properties extra = new Properties();

	@Override
	public String getTypeId() {
		return "secretmem";
	}

	@Override
	public void setConnectionProperties(Properties prop) {
		super.setConnectionProperties(prop);
		for(String k : KEYS) {
			String v = prop.getProperty(k);
			if( v != null ) {
				extra.setProperty(k, v);
			}
		}
	}

	@Override
	public Properties getConnectProperties() {
		Properties ret = super.getConnectProperties();
		ret.putAll(extra);
		return ret;
	}
}

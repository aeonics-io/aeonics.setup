package aeonics.manager.impl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import aeonics.data.Data;
import aeonics.entity.Storage;
import aeonics.manager.Config;
import aeonics.manager.Executor;
import aeonics.manager.Executor.Task;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.manager.Snapshot;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.CheckCaller;
import aeonics.util.Functions.Consumer;
import aeonics.util.Json;
import aeonics.util.StringUtils;

public class DefaultSnapshot extends Manager<Snapshot>
{
	private static class Implementation extends Snapshot
	{
		/**
		 * In order for {@link Snapshot.Snapshotable} entities to be able to perform a {@link CheckCaller},
		 * we use a local member method to perform the call on the handler.
		 * @param handler the handler
		 * @param data the data
		 * @throws Exception if something wrong happens
		 */
		private static void localSnapshot(Consumer<Data> handler, Data data) throws Exception { handler.accept(data); }
		
		/**
		 * In order for {@link Snapshot.Snapshotable} entities to be able to perform a {@link CheckCaller},
		 * we use a local member method to perform the call on the handler.
		 * @param handler the handler
		 * @param data the data
		 * @throws Exception if something wrong happens
		 */
		private static void localRestore(Consumer<Data> handler, Data data) throws Exception { handler.accept(data); }
		
		/**
		 * The snapshot key given at creation, until the encryption key is derived from it, or null without a key.
		 * It is never exported nor written anywhere.
		 */
		private byte[] passphrase = null;
		
		/**
		 * The snapshot encryption key, derived from the snapshot key on first use, or null to write snapshots in plain text.
		 * It is never exported nor written anywhere.
		 */
		private byte[] key = null;
		
		/**
		 * Returns the snapshot encryption key, derived on first use with the password hash of the security manager (a
		 * slow derivation, so that a short snapshot key cannot be guessed quickly from an encrypted file). The first use
		 * happens at boot, before a restore changes the configuration, so the key is always derived with the hash
		 * settings given at start.
		 * @return the encryption key, or null without a snapshot key
		 */
		private synchronized byte[] key()
		{
			if( key == null && passphrase != null )
			{
				key = StringUtils.fromHex(Manager.of(Security.class).hash(passphrase, "aeonics.snapshot".getBytes(StandardCharsets.UTF_8), null));
				Arrays.fill(passphrase, (byte) 0);
				passphrase = null;
			}
			return key;
		}
		
		public Task<String> create(String suffix)
		{
			Storage.Type store = requireStore();
			
			if( suffix == null ) suffix = "";
			suffix = suffix.replaceAll("[^a-zA-Z0-9]", "");
			suffix = suffix.substring(0, Math.min(30, suffix.length()));
			
			ZonedDateTime z = ZonedDateTime.now(ZoneId.of("UTC"));
			String prefix = z.getYear() + "-" 
				+ (z.getMonthValue() < 10 ? "0" : "") + z.getMonthValue() + "-" 
				+ (z.getDayOfMonth() < 10 ? "0" : "") + z.getDayOfMonth() + "T"
				+ (z.getHour() < 10 ? "0" : "") + z.getHour() + "-"
				+ (z.getMinute() < 10 ? "0" : "") + z.getMinute() + "-"
				+ (z.getSecond() < 10 ? "0" : "") + z.getSecond() + "Z";
			
			String name = prefix + "_" + suffix;
			
			Manager.of(Logger.class).info(Snapshot.class, "Creating snapshot {}", name);
			long start = System.currentTimeMillis();
			
			return Manager.of(Executor.class).background(() ->
			{
				Thread thread = Thread.currentThread();
				String threadName = thread.getName();
				thread.setName(threadName + " :: Snapshot");
				try
				{
					Data all = Data.map();
					for( Consumer<Data> handler : createCallback )
					{
						try
						{
							if( !(handler instanceof ModuleAwareBiConsumer) )
								throw new IllegalStateException("Invalid snapshot restore handler");
							
							String module = ((ModuleAwareBiConsumer)handler).origin().getModule().getName();
							Data data = all.get(module);
							if( !data.isMap() )
							{
								data = Data.map();
								all.put(module, data);
							}
							
							localSnapshot(handler, data);
						}
						catch(Exception e)
						{
							Manager.of(Logger.class).warning(Snapshot.class, e);
						}
					}
					
					write(store, name, all);
					
					long end = System.currentTimeMillis();
					Manager.of(Logger.class).fine(Snapshot.class, "Snapshot creation completed in " + (end-start) + "ms");
				}
				finally { thread.setName(threadName); }
			}).then(() -> name);
		}

		public Task<Void> restore(String snapshot) 
		{
			Storage.Type store = requireStore();
			if( !list().contains(snapshot) )
				throw new IllegalArgumentException("Invalid snapshot " + snapshot);
			
			// one restore at a time, the next one is refused while this one runs
			beginRestore();
			
			Manager.of(Logger.class).info(Snapshot.class, "Restoring snapshot {}", snapshot);
			long start = System.currentTimeMillis();
			
			// every file is read before any handler runs: a snapshot that cannot be read changes nothing
			Data all;
			try { all = read(store, snapshot); }
			catch(RuntimeException e) { endRestore(); throw e; }
			if( all.size() == 0 )
			{
				endRestore();
				Manager.of(Logger.class).fine(Snapshot.class, "Snapshot {} does not contain anything to restore", snapshot);
				return Manager.of(Executor.class).normalResolved((Void)null);
			}
			
			try
			{
				return Manager.of(Executor.class).background(() ->
				{
					Thread thread = Thread.currentThread();
					String threadName = thread.getName();
					thread.setName(threadName + " :: Restore");
					try
					{
						// what must not run on a partially restored system is stopped before, and started again after
						beforeRestoreCallback.trigger(snapshot);
						
						for( Consumer<Data> handler : restoreCallback )
						{
							try
							{
								if( !(handler instanceof ModuleAwareBiConsumer) )
									throw new IllegalStateException("Invalid snapshot restore handler");
								
								String module = ((ModuleAwareBiConsumer)handler).origin().getModule().getName();
								if( !all.containsKey(module) ) continue;
								
								localRestore(handler, all.get(module));
							}
							catch(Exception e)
							{
								Manager.of(Logger.class).warning(Snapshot.class, e);
							}
						}
						
						long end = System.currentTimeMillis();
						Manager.of(Logger.class).fine(Snapshot.class, "Snapshot restoration completed in " + (end-start) + "ms");
						Manager.of(Config.class).set(Snapshot.class, "current", snapshot);
					}
					finally
					{
						// the restore lasts until the after restore handlers have run
						try { afterRestoreCallback.trigger(snapshot); }
						finally
						{
							endRestore();
							thread.setName(threadName);
						}
					}
				});
			}
			catch(RuntimeException e) { endRestore(); throw e; }
		}

		public Collection<String> list()
		{
			// without a store there is no snapshot: the queries (list, exists, latest) answer so, and the system
			// runs without snapshots, while the operations on snapshot content are refused
			Storage.Type store = this.store;
			if( store == null ) return Collections.emptyList();
			return store.tree("").stream()
				.filter((s) -> s.endsWith("/"))
				.map(name -> name.substring(0, name.length()-1))
				.collect(Collectors.toList());
		}

		public void remove(String snapshot)
		{
			Storage.Type store = requireStore();
			// only an existing snapshot is removed: anything else (blank, a path inside a snapshot or resolving to the
			// snapshot folder itself) would be normalized by the store and remove one file or every snapshot
			if( snapshot == null || !list().contains(snapshot) )
				throw new IllegalArgumentException("Invalid snapshot " + snapshot);
			store.remove(snapshot);
		}

		public void clear()
		{
			Storage.Type store = this.store;
			if( store != null ) store.clear();
		}

		public boolean exists(String snapshot) 
		{
			Storage.Type store = this.store;
			// only an exact snapshot name, one entry of the list, exists: a trailing slash or a path inside or around a
			// snapshot would be normalized by the store and name something else
			if( store == null || snapshot == null ) return false;
			return list().contains(snapshot);
		}
		
		/**
		 * Reads every module of a stored snapshot. A snapshot is either all plain or all encrypted, and with a snapshot
		 * key only an encrypted one is accepted, so that its files cannot be replaced by plain ones.
		 * @param store the snapshot store
		 * @param snapshot the snapshot name
		 * @return the content of each module, by module name
		 * @throws IllegalStateException if the snapshot cannot be read
		 */
		private Data read(Storage.Type store, String snapshot)
		{
			Collection<String> files = store.tree(snapshot);
			Data all = Data.map();
			if( files == null ) return all;
			
			byte[] key = key();
			boolean encrypted = files.stream().anyMatch(file -> file.endsWith(".enc"));
			boolean plain = files.stream().anyMatch(file -> file.endsWith(".json"));
			if( encrypted && plain )
				throw new IllegalStateException("The snapshot " + snapshot + " mixes plain and encrypted files");
			if( encrypted && key == null )
				throw new IllegalStateException("The snapshot " + snapshot + " is encrypted: the snapshot key is required to restore it");
			if( plain && key != null )
				throw new IllegalStateException("The snapshot " + snapshot + " is not encrypted: with a snapshot key, only encrypted snapshots are restored");
			
			for( String file : files )
			{
				try
				{
					if( file.endsWith(".json") )
						all.put(file.substring(0, file.length() - 5), store.getData(snapshot + "/" + file));
					else if( file.endsWith(".enc") )
						all.put(file.substring(0, file.length() - 4), Json.decode(new String(Manager.of(Security.class).decrypt(store.getString(snapshot + "/" + file), key), StandardCharsets.UTF_8)));
				}
				catch(SecurityException e) { throw new IllegalStateException("The snapshot " + snapshot + " cannot be decrypted with the snapshot key"); }
				catch(Exception e) { throw new IllegalStateException("The snapshot " + snapshot + " cannot be read: " + file); }
			}
			return all;
		}
		
		public void upload(byte[] snapshot, String key)
		{
			Storage.Type store = requireStore();
			if( snapshot == null ) throw new IllegalArgumentException("The snapshot must contain one root folder with the snapshot content");
			
			// the whole zip is read and checked before anything is stored: one root folder, listed as a folder entry
			// of its own and named as a created snapshot, holding the module files only, all plain or all encrypted
			String root = null;
			Map<String, byte[]> files = new LinkedHashMap<>();
			try( ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(snapshot)) )
			{
				ZipEntry ze;
				while( (ze = zip.getNextEntry()) != null )
				{
					String name = ze.getName();
					if( ze.isDirectory() )
					{
						if( name.indexOf('/') != name.length() - 1 ) throw new IllegalArgumentException("The snapshot must contain only the root snapshot folder and its files");
						if( root != null ) throw new IllegalArgumentException("The snapshot can only contain one root folder");
						root = name.substring(0, name.length() - 1);
					}
					else if( files.put(name, zip.readAllBytes()) != null )
						throw new IllegalArgumentException("The snapshot contains the same file twice: " + name);
				}
			}
			catch(IllegalArgumentException e) { throw e; }
			catch(Exception e) { throw new IllegalArgumentException("The snapshot is not a valid zip file"); }
			
			if( root == null ) 
				throw new IllegalArgumentException("The snapshot must contain one root folder with the snapshot content");
			if( !root.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}-\\d{2}-\\d{2}Z_[a-zA-Z0-9]{0,30}") )
				throw new IllegalArgumentException("The snapshot root folder name is not valid");
			if( exists(root) )
				throw new IllegalArgumentException("Duplicate snapshot name. Remove the old one before uploading.");
			
			boolean encrypted = false, plain = false;
			Data all = Data.map();
			for( Map.Entry<String, byte[]> entry : files.entrySet() )
			{
				String name = entry.getKey();
				if( !name.startsWith(root + "/") ) throw new IllegalArgumentException("The snapshot must contain only the root snapshot folder and its files");
				String file = name.substring(root.length() + 1);
				if( !file.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*\\.(json|enc)") ) throw new IllegalArgumentException("The snapshot contains a file that is not a snapshot file: " + file);
				
				Data data;
				if( file.endsWith(".enc") )
				{
					encrypted = true;
					if( key == null || key.isBlank() ) throw new IllegalArgumentException("The snapshot is encrypted: its key is required to upload it");
					try { data = Json.decode(new String(Manager.of(Security.class).decrypt(new String(entry.getValue(), StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8)); }
					catch(SecurityException e) { throw new IllegalArgumentException("The snapshot cannot be decrypted with the given key"); }
					catch(Exception e) { data = null; }
					file = file.substring(0, file.length() - 4);
				}
				else
				{
					plain = true;
					try { data = Json.decode(new String(entry.getValue(), StandardCharsets.UTF_8)); }
					catch(Exception e) { data = null; }
					file = file.substring(0, file.length() - 5);
				}
				
				if( data == null || !data.isMap() ) throw new IllegalArgumentException("The snapshot contains a file that is not a snapshot file: " + name);
				if( all.containsKey(file) ) throw new IllegalArgumentException("The snapshot contains the same module twice: " + file);
				all.put(file, data);
			}
			if( encrypted && plain )
				throw new IllegalArgumentException("The snapshot mixes plain and encrypted files");
			if( all.size() == 0 )
				throw new IllegalArgumentException("The snapshot contains no snapshot file");
			
			// stored as this system stores its own snapshots; a snapshot that cannot be stored entirely is removed
			try { write(store, root, all); }
			catch(Exception e)
			{
				try { store.remove(root); } catch(Exception x) { /* nothing more can be done */ }
				throw new RuntimeException("The snapshot could not be stored", e);
			}
		}
		
		/**
		 * Writes the modules of a snapshot as this system stores its snapshots: encrypted with the snapshot key, or
		 * plain without one.
		 * @param store the snapshot store
		 * @param name the snapshot name
		 * @param all the content of each module, by module name
		 */
		private void write(Storage.Type store, String name, Data all)
		{
			byte[] key = key();
			for( Map.Entry<String, Data> module : all.entrySet() )
			{
				if( key == null )
					store.put(name + "/" + module.getKey() + ".json", module.getValue());
				else
					store.put(name + "/" + module.getKey() + ".enc", Manager.of(Security.class).encrypt(module.getValue().toString().getBytes(StandardCharsets.UTF_8), key));
			}
		}
		
		public byte[] download(String name, String key)
		{
			Storage.Type store = requireStore();
			if( !exists(name) ) throw new IllegalArgumentException("Invalid snapshot " + name);
			
			// read with the snapshot key of this system, written again for the transfer
			Data all = read(store, name);
			ByteArrayOutputStream file = new ByteArrayOutputStream();
			try( ZipOutputStream zip = new ZipOutputStream(file) )
			{
				zip.putNextEntry(new ZipEntry(name + "/"));
				for( Map.Entry<String, Data> module : all.entrySet() )
				{
					byte[] content = module.getValue().toString().getBytes(StandardCharsets.UTF_8);
					if( key == null || key.isBlank() )
						zip.putNextEntry(new ZipEntry(name + "/" + module.getKey() + ".json"));
					else
					{
						zip.putNextEntry(new ZipEntry(name + "/" + module.getKey() + ".enc"));
						content = Manager.of(Security.class).encrypt(content, key.getBytes(StandardCharsets.UTF_8)).getBytes(StandardCharsets.US_ASCII);
					}
					zip.write(content);
				}
				zip.finish();
			}
			catch(Exception e) { throw new RuntimeException(e); }
			
			return file.toByteArray();
		}

		public String latest() 
		{
			Storage.Type store = this.store;
			if( store == null ) return null;
			
			return store.tree("").stream()
				.filter((name) -> name.endsWith("/"))
				.sorted(Comparator.reverseOrder())
				.map(name -> name.substring(0, name.length()-1))
				.findFirst()
				.orElse(null);
		}
		
		/** the snapshot store, null when it could not be set up; read once per operation, a reconfiguration may replace it */
		private volatile Storage.Type store = null; 
		
		/**
		 * Ensures that the snapshot store is available. Without it (no file storage template, or a snapshot folder that
		 * could not be set up), every operation that reads or writes snapshot content is refused with a clear state error.
		 * @return the snapshot store
		 * @throws IllegalStateException if the snapshot store is not available
		 */
		private Storage.Type requireStore()
		{
			Storage.Type store = this.store;
			if( store == null )
				throw new IllegalStateException("The snapshot store is not available: the snapshot folder could not be set up");
			return store;
		}
		
		public void config(String key, Data value)
		{
			if( Config.implodeName(Snapshot.class, "path").equals(key) )
			{
				try
				{
					if( store == null )
					{
						store = Factory.of(Storage.class).get(Storage.File.class)
							.create(Data.map().put("parameters", Data.map().put("root", value)))
							.name("Snapshot storage")
							.internal(true)
							.snapshotMode(SnapshotMode.NONE);
					}
					else
						store.parameter("root", value);
				}
				catch(Exception e)
				{
					Manager.of(Logger.class).warning(Snapshot.class, "Could not initialize destination storage {}", value);
					Manager.of(Logger.class).fine(Snapshot.class, e);
					store = null;
				}
			}
		}
	}
	
	protected Class<? extends DefaultSnapshot.Implementation> defaultTarget() { return DefaultSnapshot.Implementation.class; }
	protected Supplier<? extends DefaultSnapshot.Implementation> defaultCreator() { return DefaultSnapshot.Implementation::new; }
	
	public Template<? extends Snapshot> template()
	{
		return super.template()
			.summary("Persistent snapshot")
			.description("Manages system snapshots in a specified local directory and stores data as separate JSON files for each plugin. "
				+ "When a snapshot key is given at creation (AEONICS_SECURITY_SNAPSHOT_KEY), every file is encrypted with it, "
				+ "and only snapshots encrypted with the same key are restored. The setup generates one at the first boot of an "
				+ "installation when none is given. Without a key, snapshots are written in plain text, "
				+ "and encrypted ones cannot be restored. The encryption key is derived with the password hash, its rounds and pepper "
				+ "as given at start: changing them makes the encrypted snapshots unreadable, as it does the passwords. "
				+ "A download is written again for the transfer, encrypted with a key chosen for it or in plain text, and an upload "
				+ "is decrypted with its transfer key and stored as this system stores its snapshots, so the snapshot key is never needed.")
			.config(Snapshot.class, new Parameter("path")
				.summary("Snapshot folder path")
				.description("The path to the snapshot folder. It is required: an empty or blank path is refused. "
					+ "The folder belongs to the snapshots alone: clearing the snapshots empties the whole folder.")
				.format(Parameter.Format.TEXT)
				.min(1)
				.rule(Parameter.Rule.NOT_BLANK)
				.defaultValue("snapshots"))
			.onCreate((config, instance) ->
			{
				// undocumented parameter on purpose
				// so that it does not get snapshotted and is not readable or
				// settable other than from here
				if( config.isMap("parameters") && !config.get("parameters").isEmpty("key") )
					((Implementation)instance).passphrase = config.get("parameters").asString("key").getBytes(StandardCharsets.UTF_8);
				else
					Manager.of(Logger.class).warning(Snapshot.class, "No snapshot key configured: snapshots are written in plain text. Set AEONICS_SECURITY_SNAPSHOT_KEY for production use.");
			});
	}
}

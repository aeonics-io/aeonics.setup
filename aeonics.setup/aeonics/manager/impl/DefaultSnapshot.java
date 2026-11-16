package aeonics.manager.impl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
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
		
		/**
		 * Logs why a snapshot is refused, and returns the error to throw: the caller of a restore may not show the reason.
		 * @param message the reason
		 * @return the error to throw
		 */
		private static IllegalStateException refuse(String message)
		{
			Manager.of(Logger.class).warning(Snapshot.class, message);
			return new IllegalStateException(message);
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
					
					byte[] key = key();
					for( Map.Entry<String, Data> files : all.entrySet() )
					{
						if( key == null )
							store.put(name + "/" + files.getKey() + ".json", files.getValue());
						else
							store.put(name + "/" + files.getKey() + ".enc", Manager.of(Security.class).encrypt(files.getValue().toString().getBytes(StandardCharsets.UTF_8), key));
					}
					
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
			
			Manager.of(Logger.class).info(Snapshot.class, "Restoring snapshot {}", snapshot);
			long start = System.currentTimeMillis();
			
			Collection<String> files = store.tree(snapshot);
			if( files == null || files.size() == 0 )
			{
				Manager.of(Logger.class).fine(Snapshot.class, "Snapshot {} does not contain anything to restore", snapshot);
				return Manager.of(Executor.class).normalResolved((Void)null);
			}
			
			// every file is read before any handler runs: a snapshot that cannot be read changes nothing. A snapshot is
			// either all plain or all encrypted, and with a snapshot key only an encrypted one is accepted, so that its
			// files cannot be replaced by plain ones
			byte[] key = key();
			boolean encrypted = files.stream().anyMatch(file -> file.endsWith(".enc"));
			boolean plain = files.stream().anyMatch(file -> file.endsWith(".json"));
			if( encrypted && plain )
				throw refuse("The snapshot " + snapshot + " mixes plain and encrypted files");
			if( encrypted && key == null )
				throw refuse("The snapshot " + snapshot + " is encrypted: the snapshot key is required to restore it");
			if( plain && key != null )
				throw refuse("The snapshot " + snapshot + " is not encrypted: with a snapshot key, only encrypted snapshots are restored");
			
			Data all = Data.map();
			for( String file : files )
			{
				try
				{
					if( file.endsWith(".json") )
						all.put(file.substring(0, file.length() - 5), store.getData(snapshot + "/" + file));
					else if( file.endsWith(".enc") )
						all.put(file.substring(0, file.length() - 4), Json.decode(new String(Manager.of(Security.class).decrypt(store.getString(snapshot + "/" + file), key), StandardCharsets.UTF_8)));
				}
				catch(SecurityException e) { throw refuse("The snapshot " + snapshot + " cannot be decrypted with the snapshot key"); }
				catch(Exception e) { throw refuse("The snapshot " + snapshot + " cannot be read: " + file); }
			}
			
			return Manager.of(Executor.class).background(() ->
			{
				Thread thread = Thread.currentThread();
				String threadName = thread.getName();
				thread.setName(threadName + " :: Restore");
				try
				{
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
				finally { thread.setName(threadName); }
			});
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

		public boolean exists(String snapshot) 
		{
			Storage.Type store = this.store;
			// only an exact snapshot name, one entry of the list, exists: a trailing slash or a path inside or around a
			// snapshot would be normalized by the store and name something else
			if( store == null || snapshot == null ) return false;
			return list().contains(snapshot);
		}
		
		public void upload(byte[] snapshot)
		{
			Storage.Type store = requireStore();
			try( ByteArrayInputStream bais = new ByteArrayInputStream(snapshot) )
			{
				String snapshotName = null;
				ZipEntry ze;
				
				// first pass : check integrity and content
				try( ZipInputStream zip = new ZipInputStream(bais) )
				{	
					while( (ze = zip.getNextEntry()) != null )
					{
						Path p = Paths.get(ze.getName()).normalize();
						if( p.getNameCount() < 2 )
						{
							if( !ze.isDirectory() ) throw new IllegalArgumentException("The snapshot must contain only the root snapshot folder and no extra files on the side");
							if( snapshotName != null ) throw new IllegalArgumentException("The snapshot can only contain one root folder");
							snapshotName = p.toString();
						}
					}
					
					if( snapshotName == null ) 
						throw new IllegalArgumentException("The snapshot must contain one root folder with the snapshot content");
					if( !snapshotName.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}-\\d{2}-\\d{2}Z_[a-zA-Z0-9]{0,30}") )
						throw new IllegalArgumentException("The snapshot root folder name is not valid");
					if( exists(snapshotName) )
						throw new IllegalArgumentException("Duplicate snapshot name. Remove the old one before uploading.");
				}
				
				bais.reset();
				
				// second pass : copy to storage
				try( ZipInputStream zip = new ZipInputStream(bais) )
				{
					while( (ze = zip.getNextEntry()) != null )
					{
						Path p = Paths.get(ze.getName()).normalize();
						if( p.getNameCount() < 2 || ze.isDirectory() ) continue;
						
						store.put(p.toString(), zip.readAllBytes());
					}
				}
			}
			// the validation messages are written for the uploader
			catch(IllegalArgumentException e) { throw e; }
			catch(Exception e) { throw new RuntimeException(e); }
		}
		
		public byte[] download(String name)
		{
			Storage.Type store = requireStore();
			if( !exists(name) ) throw new IllegalArgumentException("Invalid snapshot " + name);
			
			ByteArrayOutputStream file = new ByteArrayOutputStream();
			try( ZipOutputStream zip = new ZipOutputStream(file) )
			{
				zip.putNextEntry(new ZipEntry(name + "/"));
				for( String path : store.list(name + "/") )
				{
					zip.putNextEntry(new ZipEntry(path));
					zip.write(store.get(path));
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
				+ "and only snapshots encrypted with the same key are restored. Without a key, snapshots are written in plain text, "
				+ "and encrypted ones cannot be restored. The encryption key is derived with the password hash, its rounds and pepper "
				+ "as given at start: changing them makes the encrypted snapshots unreadable, as it does the passwords.")
			.config(Snapshot.class, new Parameter("path")
				.summary("Snapshot folder path")
				.description("The path to the snapshot folder. It is required: an empty or blank path is refused.")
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

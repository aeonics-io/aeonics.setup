package aeonics.manager.impl;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.manager.Snapshot;
import aeonics.manager.Vault;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.CheckCaller;
import aeonics.util.Json;
import aeonics.util.StringUtils;

public class DefaultVault extends Manager<Vault>
{
	private static class Implementation extends Vault
	{
		/**
		 * This is the salt used to further protect the data encryption key. Data is encrypted in all cases with a key provided 
		 * by the entity. If a salt is set, then the encryption key is merged with that specific value which makes it impossible to 
		 * decrypt the value even with the correct key given by the entity, unless the same salt is provided. This adds a layer of 
		 * protection to the data encryption.
		 * 
		 * This value can only be set by the template builder function.
		 */
		private String salt = null;
		
		/**
		 * The salt of the keys when no private salt is set. It is the same in every deployment, so it protects
		 * nothing: it only turns any key into a key of the encryption size, so that two different keys never give the
		 * same encryption key (a key and its repetition included) and the empty key is a key like any other.
		 */
		private static final String INTERNAL_SALT = "718bf326de33268c3807b259e07a48007d112eb4c2a5e296875e5b0d346985c8";
		
		/**
		 * Combines a value with a salt (the private salt, or the internal one): an HMAC-SHA256 keyed with the salt, over
		 * a label that keeps names, keys and the null key apart, then the value. The private salt is a secret, so a keyed
		 * hash is enough: a password hash would only make every vault access slow.
		 * @param salt the salt
		 * @param label what the value is (name, key or null key)
		 * @param value the value
		 * @return the raw HMAC bytes
		 */
		private static byte[] mac(String salt, String label, String value)
		{
			try
			{
				Mac mac = Mac.getInstance("HmacSHA256");
				mac.init(new SecretKeySpec(salt.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
				mac.update(label.getBytes(StandardCharsets.UTF_8));
				mac.update((byte) 0);
				return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
			}
			catch(Exception e)
			{
				throw new SecurityException("Vault salt cannot be applied");
			}
		}
		
		/**
		 * Returns the stored name of an entry: the name combined with the private salt in hex, or the name as-is without salt
		 * @param name the name
		 * @return the stored name
		 */
		private String storedName(String name)
		{
			if( salt == null ) return name;
			return StringUtils.toHexLower(mac(salt, "name", name));
		}
		
		/**
		 * Returns the encryption key of an entry: the key combined with the private salt, or with the internal salt
		 * without one. The null key has its own label, so no key a caller gives (whatever its text) is the null key.
		 * @param key the key, may be null
		 * @return the encryption key
		 */
		private byte[] storedKey(String key)
		{
			String s = salt == null ? INTERNAL_SALT : salt;
			if( key == null ) return mac(s, "no key", "");
			return mac(s, "key", key);
		}
		
		public void config(String key, Data value)
		{
			// move temporary local storage to real storage if it is set after setting some values
			if( Config.implodeName(Vault.class, "storage").equals(key) )
			{
				Storage.Type storage = Registry.of(Storage.class).get(value.asString());
				if( storage != null )
				{
					synchronized(store)
					{
						for( Map.Entry<String, String> e : store.entrySet() )
							storage.put("vault/" + e.getKey(), e.getValue());
						store.clear();
					}
				}
			}
		}
		
		private Map<String, String> store = new ConcurrentHashMap<>();
		
		public Data get(String name, String key) throws SecurityException
		{
			Objects.requireNonNull(name);
			
			if( name.length() > 0 && name.charAt(0) == '_' )
			{
				try { CheckCaller.require(this.getClass(), "get", 0, true); }
				catch(IllegalCallerException e) { throw new SecurityException("Name reserved for owning entity."); }
			}
			
			name = storedName(name);
			byte[] k = storedKey(key);
			
			Storage.Type storage = Registry.of(Storage.class).get(Manager.of(Config.class).get(Vault.class, "storage").asString());
			String value = null;
			if( storage == null )
				value = store.get(name);
			else
				value = storage.getString("vault/" + name);
			if( value == null ) return Data.empty();
			
			return Json.decode(new String(Manager.of(Security.class).decrypt(value, k), StandardCharsets.UTF_8));
		}

		public void set(String name, Data value, String key) throws SecurityException
		{
			Objects.requireNonNull(name);
			
			if( name.length() > 0 && name.charAt(0) == '_' )
			{
				try { CheckCaller.require(this.getClass(), "set", 0, true); }
				catch(IllegalCallerException e) { throw new SecurityException("Name reserved for owning entity."); }
			}
			
			if( value == null ) value = Data.empty();
			
			name = storedName(name);
			byte[] k = storedKey(key);
			
			// the key check and the write are one step: no other set, remove or move to the storage comes in between
			synchronized(store)
			{
				Storage.Type storage = Registry.of(Storage.class).get(Manager.of(Config.class).get(Vault.class, "storage").asString());
				String existing = null;
				if( storage == null )
					existing = store.get(name);
				else
					existing = storage.getString("vault/" + name);
				if( existing != null )
				{
					// try to decrypt to ensure the key matches
					Manager.of(Security.class).decrypt(existing, k);
				}
				
				if( storage == null )
					store.put(name, Manager.of(Security.class).encrypt(Json.encode(value).getBytes(StandardCharsets.UTF_8), k));
				else
					storage.put("vault/" + name, Manager.of(Security.class).encrypt(Json.encode(value).getBytes(StandardCharsets.UTF_8), k));
			}
		}
		
		public void remove(String name, String key) throws SecurityException
		{
			Objects.requireNonNull(name);
			
			if( name.length() > 0 && name.charAt(0) == '_' )
			{
				try { CheckCaller.require(this.getClass(), "remove", 0, true); }
				catch(IllegalCallerException e) { throw new SecurityException("Name reserved for owning entity."); }
			}
			
			name = storedName(name);
			byte[] k = storedKey(key);
			
			// the key check and the removal are one step: no other set, remove or move to the storage comes in between
			synchronized(store)
			{
				Storage.Type storage = Registry.of(Storage.class).get(Manager.of(Config.class).get(Vault.class, "storage").asString());
				String value = null;
				if( storage == null )
					value = store.get(name);
				else
					value = storage.getString("vault/" + name);
				if( value == null ) return;
				
				// try to decrypt to ensure the key matches
				Manager.of(Security.class).decrypt(value, k);
				
				if( storage == null )
					store.remove(name);
				else
					storage.remove("vault/" + name);
			}
		}

		public Data get(String name, Entity owner) throws SecurityException
		{
			try { CheckCaller.require(owner.getClass(), null, 0, true); }
			catch(IllegalCallerException e) { throw new SecurityException("This method can only be called from the owning entity"); }
			
			return get("_"+owner.type()+"_"+owner.id()+"_"+name, owner.id());
		}

		public void set(String name, Data value, Entity owner) throws SecurityException
		{
			try { CheckCaller.require(owner.getClass(), null, 0, true); }
			catch(IllegalCallerException e) { throw new SecurityException("This method can only be called from the owning entity"); }
			
			set("_"+owner.type()+"_"+owner.id()+"_"+name, value, owner.id());
		}

		public void remove(String name, Entity owner) throws SecurityException
		{
			try { CheckCaller.require(owner.getClass(), null, 0, true); }
			catch(IllegalCallerException e) { throw new SecurityException("This method can only be called from the owning entity"); }
			
			remove("_"+owner.type()+"_"+owner.id()+"_"+name, owner.id());
		}
	}
	
	protected Class<? extends DefaultVault.Implementation> defaultTarget() { return DefaultVault.Implementation.class; }
	protected Supplier<? extends DefaultVault.Implementation> defaultCreator() { return DefaultVault.Implementation::new; }
	
	@Override
	public Template<? extends Vault> template()
	{
		return super.template()
			.summary("Simple vault")
			.description("This vault implementation stores data in memory and offers class instance access protection. "
				+ "A null key is allowed: such a value is protected by the vault salt only, and is not protected at all without a salt.")
			.config(Vault.class, new Parameter("storage")
				.summary("Storage")
				.description("The name or id of the storage for encrypted data. If the storage does not exist, a local temporary (ouf-of-storage) location is used instead. "
					+ "A vault storage is outside snapshots: a snapshot holds no entry of it, and a restore leaves it as it is.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue(() -> Data.empty()))
			.onCreate((config, instance) ->
			{
				// undocumented parameter on purpose
				// so that it does not get snapshotted and is not readdable or 
				// settable other than from here
				if( config.isMap("parameters") && !config.get("parameters").isEmpty("salt") )
					((Implementation)instance).salt = config.get("parameters").asString("salt");
				else
					Manager.of(Logger.class).warning(Vault.class, "No vault salt configured. Set AEONICS_SECURITY_VAULT_SALT for production use.");
				
				Snapshot.onRestore((data) ->
				{
					if( !(Manager.of(Vault.class) instanceof Implementation) ) return;
					if( data == null || !data.isMap() || !data.isMap("vault") ) return;
					// a vault storage is outside snapshots: the vault follows its storage. The storage setting read here is the
					// restored one: the setup plugin registers its configuration restore handler before it creates the vault,
					// and the handlers run in the order they were registered
					if( Registry.of(Storage.class).get(Manager.of(Config.class).get(Vault.class, "storage").asString()) != null ) return;
					
					// the vault becomes the one of the snapshot, an empty one included
					Implementation vault = (Implementation) Manager.of(Vault.class);
					synchronized(vault.store)
					{
						vault.store.clear();
						data.get("vault").entrySet().forEach((entry) -> 
						{
							vault.store.put(entry.getKey(), entry.getValue().asString());
						});
					}
				});
				
				Snapshot.onSnapshot((data) ->
				{
					if( !(Manager.of(Vault.class) instanceof Implementation) ) return;
					if( data == null || !data.isMap() ) return;
					
					Data d = Data.map();
					Implementation vault = (Implementation) Manager.of(Vault.class);
					vault.store.entrySet().forEach((entry) -> 
					{
						d.put(entry.getKey(), entry.getValue());
					});
					
					data.put("vault", d);
				});
			});
	}
}

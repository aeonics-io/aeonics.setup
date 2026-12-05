package local;

import java.io.Closeable;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

import aeonics.Plugin;
import aeonics.data.Data;
import aeonics.entity.*;
import aeonics.entity.Step.Destination;
import aeonics.entity.Step.Origin;
import aeonics.entity.security.*;
import aeonics.manager.*;
import aeonics.manager.Lifecycle.Phase;
import aeonics.manager.impl.DefaultConfig;
import aeonics.manager.impl.DefaultExecutor;
import aeonics.manager.impl.DefaultLifecycle;
import aeonics.manager.impl.DefaultLogger;
import aeonics.manager.impl.DefaultMonitor;
import aeonics.manager.impl.DefaultNetwork;
import aeonics.manager.impl.DefaultScheduler;
import aeonics.manager.impl.DefaultSecurity;
import aeonics.manager.impl.DefaultSnapshot;
import aeonics.manager.impl.DefaultTimeout;
import aeonics.manager.impl.DefaultTranslator;
import aeonics.manager.impl.DefaultVault;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.template.Relationship;
import aeonics.util.Hardware;
import aeonics.util.Json;
import aeonics.util.Snapshotable.SnapshotMode;
import aeonics.util.Tuples.Tuple;

public class Main extends Plugin
{
	private String adminHash = null;
	private String adminSalt = null;
	private String vaultSalt = null;
	private String hashPepper = null;
	private String adminMfa = null;
	private String snapshotKey = null;
	
	public Main()
	{
		// allow the user to provide the default hash/salt for the admin password
		adminHash = System.getProperty("AEONICS_SECURITY_ADMIN_HASH");
		if( adminHash == null || adminHash.isBlank() ) adminHash = System.getenv("AEONICS_SECURITY_ADMIN_HASH");
		if( adminHash == null || adminHash.isBlank() ) adminHash = null;
		else System.clearProperty("AEONICS_SECURITY_ADMIN_HASH");
		
		adminSalt = System.getProperty("AEONICS_SECURITY_ADMIN_SALT");
		if( adminSalt == null || adminSalt.isBlank() ) adminSalt = System.getenv("AEONICS_SECURITY_ADMIN_SALT");
		if( adminSalt == null || adminSalt.isBlank() ) adminSalt = null;
		else System.clearProperty("AEONICS_SECURITY_ADMIN_SALT");
		
		vaultSalt = System.getProperty("AEONICS_SECURITY_VAULT_SALT");
		if( vaultSalt == null || vaultSalt.isBlank() ) vaultSalt = System.getenv("AEONICS_SECURITY_VAULT_SALT");
		if( vaultSalt == null || vaultSalt.isBlank() ) vaultSalt = null;
		else System.clearProperty("AEONICS_SECURITY_VAULT_SALT");

		hashPepper = System.getProperty("AEONICS_SECURITY_HASH_PEPPER");
		if( hashPepper == null || hashPepper.isBlank() ) hashPepper = System.getenv("AEONICS_SECURITY_HASH_PEPPER");
		if( hashPepper == null || hashPepper.isBlank() ) hashPepper = null;
		else System.clearProperty("AEONICS_SECURITY_HASH_PEPPER");

		adminMfa = System.getProperty("AEONICS_SECURITY_ADMIN_MFA");
		if( adminMfa == null || adminMfa.isBlank() ) adminMfa = System.getenv("AEONICS_SECURITY_ADMIN_MFA");
		if( adminMfa == null || adminMfa.isBlank() ) adminMfa = null;
		else System.clearProperty("AEONICS_SECURITY_ADMIN_MFA");
		
		snapshotKey = System.getProperty("AEONICS_SECURITY_SNAPSHOT_KEY");
		if( snapshotKey == null || snapshotKey.isBlank() ) snapshotKey = System.getenv("AEONICS_SECURITY_SNAPSHOT_KEY");
		if( snapshotKey == null || snapshotKey.isBlank() ) snapshotKey = null;
		else System.clearProperty("AEONICS_SECURITY_SNAPSHOT_KEY");
	}
	
	public String summary() { return "Default v1.0.0"; }
	public String description() { return "Aeonics Default System"; }
	
	private <T extends Manager.Type> void manager(Class<T> type, Class<? extends Manager<T>> item, boolean strict, Data parameters)
	{
		if( Manager.of(type) == null )
		{
			try
			{
				T instance = item.getConstructor().newInstance().template().create(Data.map().put("parameters", parameters));
				instance.name(type.getSimpleName() + " Manager");
				Manager.set(type, instance);
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).severe(Main.class, e);
				throw new RuntimeException("Manager creation failed");
			}
		}
		else
		{
			Manager.of(Logger.class).fine(Main.class, "Manager instance of {} already set", type);
			if( strict ) throw new IllegalStateException("Manager instance already set");
		}
	}
	
	public void start()
	{
		if( Manager.of(Lifecycle.class) == Lifecycle.NOOP )
		{
			Lifecycle instance = new DefaultLifecycle()
				.template()
				.create()
				.name("Lifecycle Manager");
			Manager.replace(Lifecycle.class, instance);
		}
		
		beforeBeforeLoad();
		
		Lifecycle.before(Phase.LOAD, this::beforeLoad);
		Lifecycle.on(Phase.LOAD, this::onLoad);
		Lifecycle.after(Phase.LOAD, this::afterLoad);
		
		Lifecycle.before(Phase.CONFIG, this::beforeConfig);
		Lifecycle.on(Phase.CONFIG, this::onConfig);
		Lifecycle.after(Phase.CONFIG, this::afterConfig);
		
		Lifecycle.before(Phase.RUN, this::beforeRun);
		Lifecycle.on(Phase.RUN, this::onRun);
		Lifecycle.after(Phase.RUN, this::afterRun);
		
		Lifecycle.before(Phase.SHUTDOWN, this::beforeShutdown);
		Lifecycle.on(Phase.SHUTDOWN, this::onShutdown);
		Lifecycle.after(Phase.SHUTDOWN, this::afterShutdown);
		
		Snapshot.onSnapshot(this::onSnapshot);
		Snapshot.onRestore(this::onRestore);
		Snapshot.beforeRestore(this::beforeRestore);
		Snapshot.afterRestore(this::afterRestore);
	}
	
	private void beforeBeforeLoad()
	{
		// this needs to be set before other factories are set
		// because some may declare config parameters
		// -> this needs to run BEFORE the Lifecycle.before(Phase.LOAD) phase (or run first, but there is no order guarantee)
		
		Factory.add(new Console());
		
		manager(Config.class, DefaultConfig.class, false, null);
		
		if( Manager.of(Executor.class) == Executor.SYNCHRONOUS )
		{
			Executor instance = new DefaultExecutor().template().create().name("Executor Manager");
			Manager.replace(Executor.class, instance);
		}
	}
	
	private void beforeLoad()
	{
		/* nothing to do */
	}
	
	private void onLoad()
	{
		manager(Snapshot.class, DefaultSnapshot.class, false, Data.map().put("key", snapshotKey));
		manager(Security.class, DefaultSecurity.class, false, Data.map().put("pepper", hashPepper));
		manager(Vault.class, DefaultVault.class, false, Data.map().put("salt", vaultSalt));
		manager(Monitor.class, DefaultMonitor.class, false, null);
		manager(Scheduler.class, DefaultScheduler.class, false, null);
		manager(Timeout.class, DefaultTimeout.class, false, null);
		manager(Network.class, DefaultNetwork.class, false, null);
		manager(Translator.class, DefaultTranslator.class, false, null);
		
		// initialize static members
		DefaultLogger.register();
		
		vaultSalt = null;
		hashPepper = null;
		snapshotKey = null;
		
		Config c = Manager.of(Config.class);
		
		c.declare(Network.class, new Parameter("backlog")
			.summary("Socket Backlog")
			.description("The maximum number of pending connections to be accepted by listenning server sockets.")
			.format(Parameter.Format.NUMBER)
			.rule(Parameter.Rule.DIGIT)
			.optional(true)
			.min(1).max(5)
			.defaultValue(65535));
		
		c.declare("aeonics.setup", new Parameter("initialized")
			.summary("Default setup has been initialized")
			.description("This parameter defines if the default setup has already been initialized (true) or if it should done when starting the config phase (false)."
					+ " This is normally set by the system to detect an initial snapshot.")
			.format(Parameter.Format.BOOLEAN)
			.rule(Parameter.Rule.BOOLEAN)
			.optional(true)
			.defaultValue(false));
		c.declare(Security.class, new Parameter("initialized")
			.summary("Default security has been initialized")
			.description("This parameter defines if the default built-in security has already been initialized (true) or if it should done when starting the run phase (false)."
					+ " This is normally set by the system to detect an initial snapshot.")
			.format(Parameter.Format.BOOLEAN)
			.rule(Parameter.Rule.BOOLEAN)
			.optional(true)
			.defaultValue(false));
		
		c.declare("aeonics.manager.snapshot", new Parameter("current")
			.summary("Snapshot currently loaded")
			.description("This read-only parameter contains the name of the last restored snapshot. If set at boot time using command line parameters or environment "
				+ "variables, it defines which snapshot to load initially.")
			.format(Parameter.Format.TEXT)
			.optional(true)
			.defaultValue(null));
		
		c.declare(Provider.Local.class, new Parameter("name")
			.summary("Default Local Provider Name")
			.description("The display name of the default local provider for authentication.")
			.format(Parameter.Format.TEXT)
			.optional(true)
			.defaultValue("Username / Password"));
		
		c.declare(Security.class, new Parameter("defaultadmin")
			.summary("Default admin login")
			.description("The login of the default admin user.")
			.format(Parameter.Format.TEXT)
			.optional(true)
			.defaultValue("admin"));
	}
	
	private void afterLoad()
	{
		/* nothing to do */
	}
	
	private void beforeConfig()
	{
		String snapshot = System.getProperty("AEONICS_MANAGER_SNAPSHOT__CURRENT");
		if( snapshot == null || snapshot.isBlank() ) snapshot = System.getenv("AEONICS_MANAGER_SNAPSHOT__CURRENT");
		if( snapshot == null || snapshot.isBlank() ) snapshot = Manager.of(Snapshot.class).latest();
		
		// restore the latest snapshot
		if( snapshot != null )
		{
			try { Manager.of(Snapshot.class).restore(snapshot).await(); }
			catch(Exception e)
			{
				// starting without the data of the snapshot would initialize a fresh system beside it (a new admin,
				// default policies) and snapshot that empty state: the boot stops instead. The reason goes to the console
				// logger directly, the configured logger publishes asynchronously and would not have the time to.
				Logger.CONSOLE.severe(Snapshot.class, "The snapshot {} cannot be restored, the boot is stopped: {}", snapshot, e.getMessage());
				System.exit(1);
			}
		}
		else
			Manager.of(Logger.class).fine(Snapshot.class, "No snapshot to restore");
	}
	
	private void onConfig()
	{
		if( !Manager.of(Config.class).get("aeonics.setup", "initialized").asBool() )
		{
			setupLoggerFlow();
			setupMonitorFlow();
			Manager.of(Config.class).set(Monitor.class, "enabled", true);
			Manager.of(Config.class).set("aeonics.setup", "initialized", true);
		}
		
		new Probe() {}
			.template()
			.summary("Hardware")
			.description("This probe returns the hardware CPU and RAM metrics.")
			.create()
			.source(() ->
			{
				return Hardware.export();
			})
			.name("hardware");
	}
	
	private void afterConfig()
	{
		/* nothing to do */
	}
	
	private void beforeRun()
	{
		if( Manager.of(Logger.class) == Logger.CONSOLE )
		{
			Logger instance = new DefaultLogger().template().create();
			instance.name("Logger Manager");
			Manager.replace(Logger.class, instance);
		}
		
		// set default security settings if not initialized yet
		Config c = Manager.of(Config.class);
		if( !c.get(Security.class, "initialized").asBool() )
		{
			Manager.of(Logger.class).config(Security.class, "Setting default security settings");
			
			User.Type user = new User().template().create(Data.map().put("id", "10000000-1a00000000000000")
					.put("name", Manager.of(Config.class).get(Security.class, "defaultadmin"))
					.put("parameters", Data.map().put("display_name", "Admin User").put("active", true)))
				.addRelation("roles", Role.SUPERADMIN)
				.addRelation("groups", Group.ADMINISTRATORS)
				.<User.Type>cast()
				;
			
			Multifactor.Type mfa = new Multifactor.TOTP().template().create(Data.map().put("id", "10000000-2100000000000000"))
				.name("Time-based one-time password")
				.addRelation("roles", Role.SUPERADMIN)
				.addRelation("groups", Group.ADMINISTRATORS)
				.cast();
			
			if( this.adminHash == null || this.adminSalt == null )
			{
				// hash/salt were not provided in system properties
				// so generate a random password and hash now
				String password = Manager.of(Security.class).randomHash();
				adminSalt = Manager.of(Security.class).randomHash();
				adminHash = Manager.of(Security.class).hash(password, adminSalt);
				
				// CAUTION : this is on purpose, send it to the console and NOT to the logger
				System.out.println("****** CAUTION ******");
				System.out.println("No default admin user hash/salt were provided. A new password was generated:");
				System.out.println("\tUsername: " + user.name());
				System.out.println("\tPassword: " + password);
				System.out.println("To reuse this password without snapshot, set these environment variables:");
				System.out.println("\tAEONICS_MANAGER_SECURITY__DEFAULTADMIN=" + user.name());
				System.out.println("\tAEONICS_SECURITY_ADMIN_HASH=" + adminHash);
				System.out.println("\tAEONICS_SECURITY_ADMIN_SALT=" + adminSalt);
			}
			
			Data context = Data.map().put("username", user.name()).put("hash", adminHash).put("salt", adminSalt);
			adminHash = null; adminSalt = null;
			
			if( this.adminMfa != null )
			{
				mfa.enroll(user, Data.map().put("secret", Multifactor.TOTP.Type.secret(adminMfa)));
				this.adminMfa = null;
			}
			
			// initialize the default provider
			Provider.Type provider = new Provider.Local().template().create()
				.name(Manager.of(Config.class).get(Provider.Local.class, "name").asString());
			if( provider.join(context, user) != user )
				Manager.of(Logger.class).severe(Security.class, "Default user could not join local provider");

			new Policy.Allow().template().create(Data.map().put("parameters", Data.map().put("scope", "topic")))
				.name("Allow everyone to use any topic")
				.addRelation("rule", new Rule.MatchAll().template().create().name("Match all"))
				.<Policy.Type>cast()
				;
			
			c.set(Security.class, "initialized", true);
		}
	}
	
	private void onRun()
	{
		// start all origins
		Registry.of(Step.class).forEach((e) -> {
			if( e instanceof Origin.Type )
			{
				try { if( ((Origin.Type)e).stopped() ) ((Origin.Type)e).start(); }
				catch(Exception x) { Manager.of(Logger.class).warning(e.getClass(), x); }
			}
		});
	}
	
	/**
	 * Stops the origins a restore replaces (the internal ones are kept and keep running), so that nothing is received
	 * nor produced while the snapshot is partially restored. An origin still starting (a server retrying its bind) is
	 * stopped too, so that its retry does not start it during the restore.
	 * @param snapshot the snapshot being restored
	 */
	private void beforeRestore(String snapshot)
	{
		Registry.of(Step.class).forEach((e) -> {
			if( e instanceof Origin.Type && !e.internal() )
			{
				try { if( !((Origin.Type)e).stopped() ) ((Origin.Type)e).stop(); }
				catch(Exception x) { Manager.of(Logger.class).warning(e.getClass(), x); }
			}
		});
	}
	
	/**
	 * Starts the origins once the whole snapshot is restored, as the run phase does. A restore at boot happens before
	 * the run phase, which starts them.
	 * @param snapshot the restored snapshot
	 */
	private void afterRestore(String snapshot)
	{
		if( Manager.of(Lifecycle.class).phase() != Lifecycle.Phase.RUN ) return;
		Registry.of(Step.class).forEach((e) -> {
			if( e instanceof Origin.Type && !e.internal() )
			{
				try { if( ((Origin.Type)e).stopped() ) ((Origin.Type)e).start(); }
				catch(Exception x) { Manager.of(Logger.class).warning(e.getClass(), x); }
			}
		});
	}
	
	private void afterRun()
	{
		try
		{
			Data value = Manager.of(Vault.class).get(".check", "0000000000000000000000000000000000000000000000000000000000000000");
			
			if( value == null || value.isEmpty() || !value.isMap() || !value.asBool("success") )
				Manager.of(Logger.class).warning(Vault.class, "Vault consistency check could not be validated. First run is normal.");
			else
				Manager.of(Logger.class).config(Vault.class, "Vault consistency check pass");
			
			Manager.of(Vault.class).set(".check", Data.map().put("success", true), "0000000000000000000000000000000000000000000000000000000000000000");
		}
		catch(Exception e)
		{
			Manager.of(Logger.class).warning(Vault.class, "Vault consistency check error.", e);
		}
		
		// force a default snapshot if there are none yet
		if( Manager.of(Snapshot.class).latest() == null )
		{
			Manager.of(Scheduler.class).in((t) -> {
				Manager.of(Snapshot.class).create("auto");
			}, 10_000);
		}
	}
	
	private void beforeShutdown()
	{
		/* nothing to do */
	}
	
	private void onShutdown()
	{
		// by precaution nothing new starts during the shutdown: the scheduled tasks and the origins stop, while the
		// executor keeps running for the last tasks of the shutdown
		Scheduler scheduler = Manager.of(Scheduler.class);
		if( scheduler instanceof Closeable )
		{
			try { ((Closeable)scheduler).close(); }
			catch(Exception x) { Manager.of(Logger.class).warning(Scheduler.class, x); }
		}
		stopOrigins();
	}
	
	private void afterShutdown()
	{
		Manager.replace(Logger.class, Logger.CONSOLE);
		
		// the logger origin starts again on the next log entry: it is stopped once the logger is the console
		stopOrigins();
	}
	
	private void stopOrigins()
	{
		Registry.of(Step.class).forEach((e) -> {
			if( e instanceof Origin.Type )
			{
				try { if( !((Origin.Type)e).stopped() ) ((Origin.Type)e).stop(); }
				catch(Exception x) { Manager.of(Logger.class).warning(e.getClass(), x); }
			}
		});
	}
	
	private void onSnapshot(Data data)
	{
		if( data == null || !data.isMap() ) return;
		
		Data config = Data.list();
		Manager.of(Config.class).all().entrySet().forEach((entry) -> {
			String type = entry.getKey();
			entry.getValue().entrySet().forEach((subentry) ->
			{
				String name = subentry.getKey();
				Parameter definition = Manager.of(Config.class).definition(type, name);
				// not snapshotable values are left out entirely, name included, and so is a parameter without a value
				if( definition == null || !definition.snapshotable() || subentry.getValue() == null ) return;
				// the summary and the description come from the declaration, never from a snapshot
				config.add(Data.map()
					.put("name", Config.implodeName(type, subentry.getKey()))
					.put("value", subentry.getValue())
				);
			});
		});
		data.put("config", config);
		
		Data registry = Data.map();
		Registry.all().forEach((r) ->
		{
			Data entities = Data.list();
			r.forEach((e) -> 
			{
				if( e.snapshotMode() == SnapshotMode.NONE )
					return;
				entities.add(e.snapshot());
			});
			if( entities.size() > 0 )
				registry.put(r.category(), entities);
		});
		data.put("registry", registry);
	}
	
	private void onRestore(Data data)
	{
		if( data == null || !data.isMap() ) return;
		
		if( data.isList("config") )
		{
			Config c = Manager.of(Config.class);
			Set<String> restored = new HashSet<>();
			data.get("config").forEach(entry ->
			{
				try
				{
					// the snapshot holds this parameter: a refused value is kept, not cleared below
					Tuple<String, String> name = Config.explodeName(entry.asString("name"));
					restored.add(Config.implodeName(name));
					// a parameter no loaded plugin declares stays declared, so that its value stays in snapshots
					if( !c.declared(name.a, name.b) ) c.declare(name.a, new Parameter(name.b).optional(true));
					c.set(entry.asString("name"), entry.get("value"));
				}
				catch(IllegalArgumentException e) { Manager.of(Logger.class).warning(Snapshot.class, "Configuration value not restored, {}: the current value is kept", e.getMessage()); }
				catch(Exception e) { Manager.of(Logger.class).config(Snapshot.class, e); }
			});
			
			// the snapshotable values become the ones of the snapshot: a value it does not hold is cleared, its default applies
			c.all().forEach((type, values) -> values.forEach((name, value) ->
			{
				String key = Config.implodeName(type, name);
				Parameter definition = c.definition(type, name);
				if( value == null || restored.contains(key) || definition == null || !definition.snapshotable() ) return;
				try { c.set(type, name, null); }
				catch(IllegalArgumentException e) { Manager.of(Logger.class).warning(Snapshot.class, "Configuration value not cleared, {}: the current value is kept", e.getMessage()); }
				catch(Exception e) { Manager.of(Logger.class).config(Snapshot.class, e); }
			}));
		}
		
		if( !data.isEmpty("registry") )
		{
			// first clear all entities that are not internal and full snapshot
			Registry.all().forEach(r -> r.clear((e) -> !e.internal() && e.snapshotMode() == SnapshotMode.FULL));
			
			// then populate
			data.get("registry").entrySet().forEach((entry) -> {
				entry.getValue().forEach((entity) ->
				{
					try
					{
						SnapshotMode mode = SnapshotMode.valueOf(entity.asString("mode")); 
						Entity existing = Registry.of(entity.asString("category")).get(entity.asString("id"));
						
						switch(mode)
						{
							case FULL:
							{
								if( existing != null )
									throw new IllegalStateException("Cannot overwrite target entity " + entity);
								else
									Factory.create(entity);
								break;
							}
							case UPDATE:
							{
								if( existing == null )
									throw new IllegalStateException("Missing target entity " + entity);
								if( existing.snapshotMode() != SnapshotMode.UPDATE )
									throw new IllegalStateException("Snapshot mode mismatch for entity " + entity);
								else
									existing.template().update(asIs(entity, existing), existing);
								break;
							}
							case NONE:
							{
								break;
							}
						}
					}
					catch(Exception e)
					{
						Manager.of(Logger.class).config(Snapshot.class, "Failed to restore entity {}:{}", entity.get("type"), entity.get("id"));
						Manager.of(Logger.class).fine(Snapshot.class, e); 
						return;
					}
				});
			});
		}
	}
	
	/**
	 * Returns the update entry of a snapshot to restore an entity as it was: a parameter, of the entity or of a
	 * relation link, whose value is the current default of its definition is left without a value, so that the
	 * default keeps applying, any other value is set as is, an earlier default included.
	 * @param entry the update entry of the snapshot
	 * @param existing the entity it updates
	 * @return the entry to update the entity with
	 */
	private static Data asIs(Data entry, Entity existing)
	{
		Data copy = Data.map();
		entry.entrySet().forEach((e) -> copy.put(e.getKey(), e.getValue()));
		if( entry.isMap("parameters") )
			copy.put("parameters", withoutDefaults(entry.get("parameters"), existing.template().parameters()));
		if( entry.isMap("relationships") )
		{
			Data relationships = Data.map();
			entry.get("relationships").entrySet().forEach((r) -> relationships.put(r.getKey(), r.getValue()));
			for( Relationship definition : existing.template().relationships() )
			{
				if( !relationships.isList(definition.name()) ) continue;
				Data links = Data.list();
				for( Data link : relationships.get(definition.name()) )
					links.add(link.isMap() ? withoutDefaults(link, definition.parameters().values()) : link);
				relationships.put(definition.name(), links);
			}
			copy.put("relationships", relationships);
		}
		return copy;
	}
	
	/**
	 * Returns a copy of the values in which a value equal to the current default of its definition is left without
	 * a value.
	 * @param values the values by parameter name
	 * @param definitions the parameter definitions
	 * @return the copy of the values
	 */
	private static Data withoutDefaults(Data values, Collection<Parameter> definitions)
	{
		Data copy = Data.map();
		values.entrySet().forEach((p) -> copy.put(p.getKey(), p.getValue()));
		for( Parameter definition : definitions )
		{
			if( !copy.containsKey(definition.name()) ) continue;
			Data value = described(definition, copy.get(definition.name()));
			Data fallback = described(definition, definition.defaultValue());
			if( value != null && !value.isNull() && fallback != null && !fallback.isNull()
				&& Json.encode(value).equals(Json.encode(fallback)) )
				copy.put(definition.name(), (Object) null);
		}
		return copy;
	}
	
	/**
	 * Returns the value a JSON parameter describes when it is held as its text, any other value as is: values are
	 * compared as what they describe.
	 * @param definition the parameter definition
	 * @param value the value, may be null
	 * @return the value it describes
	 */
	private static Data described(Parameter definition, Data value)
	{
		if( value == null || !value.isString() || !definition.format().equals(Parameter.Format.JSON) ) return value;
		try { return Json.decode(value.asString()); }
		catch(Exception e) { return value; }
	}
	
	private void setupLoggerFlow()
	{
		Destination.Type destination = Factory.of(Step.class).get(Console.class).create().name("Console output");
		DefaultLogger.origin().link("data", destination, "data");
		
		Factory.of(Flow.class).get(Flow.class).create()
			.step(DefaultLogger.origin(), 1, 1)
			.step(destination, 3, 3)
			.name("Logs")
			.parameter("notes", "This data flow is used to manage the system logs.")
			;
	}
	
	private void setupMonitorFlow()
	{
		Factory.of(Flow.class).get(Flow.class).create()
			.step(DefaultMonitor.origin(), 1, 1)
			.name("Monitoring")
			.parameter("notes", "This data flow is used to manage the various metrics of the system.")
			;
	}
}

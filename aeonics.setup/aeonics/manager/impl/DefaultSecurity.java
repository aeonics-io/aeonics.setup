package aeonics.manager.impl;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.MGF1ParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.manager.Config;
import aeonics.manager.Lifecycle;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.manager.Timeout;
import aeonics.manager.Timeout.Tracker;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.Callback;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Triple;

public class DefaultSecurity extends Manager<Security>
{
	private static class Implementation extends Security
	{
		private static SecureRandom random;
		static { try { random = SecureRandom.getInstanceStrong(); } catch(Exception e) { random = null; /* ignore: there is nothing we can do about it */ } }

		private byte[] pepper = null;

		// =========================================
		//
		// CRYPTO HASH / ENCRYPT / DECRYPT
		//
		// =========================================

		private static final int keySize = 32;
		
		/**
		 * Make sure the key meets the keySize requirement of 256 bits (32 bytes).
		 * <p>The key is used as given, not derived: a short key is repeated, so it is equivalent to its own repetitions
		 * ("k" and "kk") and is as weak as it is short. The caller provides a long random key, or derives one.</p>
		 */
		private byte[] normalizeKey(byte[] key)
		{
			if( key.length == keySize ) return key;
			else if( key.length < keySize )
			{
				byte[] bigger = new byte[keySize];
				for( int i = 0; i < bigger.length; i++ )
					bigger[i] = key[i % key.length];
				return bigger;
			}
			else
			{
				byte[] smaller = new byte[keySize];
				System.arraycopy(key, 0, smaller, 0, keySize);
				for( int i = keySize; i < key.length; i++ )
					smaller[i % keySize] ^= key[i];
				return smaller;
			}
		}
		
		public String encrypt(byte[] value, byte[] key)
		{
			try
			{
				Objects.requireNonNull(value);
				Objects.requireNonNull(key);
				if( key.length == 0 ) throw new IllegalArgumentException("Invalid empty key");
			
				byte[] nkey = normalizeKey(key);
				
				Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
				cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(nkey, "AES"));
				byte[] iv = cipher.getIV();
				
				if( iv.length > 0xFF ) throw new IllegalStateException("IV length exceeds single byte limit");
				
				ByteArrayOutputStream tmp = new ByteArrayOutputStream();
				tmp.write(iv.length);
				tmp.write(iv);
				tmp.write(cipher.doFinal(value));
					
				return Base64.getEncoder().encodeToString(tmp.toByteArray());
			}
			catch(Exception e)
			{
				throw new SecurityException("Encrypt failed");
			}
		}
		
		public String encrypt(byte[] value, PublicKey key)
		{
			try
			{
				Objects.requireNonNull(value);
				Objects.requireNonNull(key);
				
				KeyGenerator keygen = KeyGenerator.getInstance("AES");
				keygen.init(256, random);
	            SecretKey symmetricKey = keygen.generateKey();
				
	            byte[] iv = new byte[12];
	            random.nextBytes(iv);
				Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
				cipher.init(Cipher.ENCRYPT_MODE, symmetricKey, new GCMParameterSpec(128, iv), random);
				
				Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
		        rsa.init(Cipher.ENCRYPT_MODE, key, new OAEPParameterSpec(
		        	"SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT), random);
		        byte[] encKey = rsa.doFinal(symmetricKey.getEncoded());
		        if( encKey.length > 0xFFFF ) throw new IllegalArgumentException("Key length overflow");
		        
				ByteArrayOutputStream tmp = new ByteArrayOutputStream();
				tmp.write((encKey.length >>> 8) & 0xFF);
				tmp.write(encKey.length & 0xFF);
				tmp.write(encKey);
				tmp.write((iv.length >> 8) & 0xFF);
				tmp.write(iv.length & 0xFF);
				tmp.write(iv);
				tmp.write(cipher.doFinal(value));
					
				return Base64.getEncoder().encodeToString(tmp.toByteArray());
			}
			catch(Exception e)
			{
				throw new SecurityException("Encrypt failed");
			}
		}
		
		public byte[] decrypt(String value, byte[] key)
		{
			try
			{
				Objects.requireNonNull(value);
		        Objects.requireNonNull(key);
		        
				byte[] decoded = Base64.getDecoder().decode(value);
				byte[] nkey = normalizeKey(key);
				Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
				/* AES has a block-size of 128 bits in all its variants.
				 * The number in AES-128/192/256 is the key-size.
				 * Since the block-size is 128 bits, GCM works exactly the same way for AES-256 as it does for AES-128.
				 * So we hardcode the "tLen" parameter to 128 bits 
				 *     InvalidAlgorithmParameterException: Unsupported TLen value; must be one of {128, 120, 112, 104, 96}
				 */
				GCMParameterSpec params = new GCMParameterSpec(128, Arrays.copyOfRange(decoded, 1, decoded[0]+1));
				cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(nkey, "AES"), params);
				
				return cipher.doFinal(Arrays.copyOfRange(decoded, decoded[0]+1, decoded.length));
			}
			catch(Exception e)
			{
				throw new SecurityException("Decrypt failed");
			}
		}
		
		public byte[] decrypt(String value, PrivateKey key)
		{
			try
			{
				Objects.requireNonNull(value);
		        Objects.requireNonNull(key);
		        
				byte[] decoded = Base64.getDecoder().decode(value);
				
				int encKeyLength = ((decoded[0] & 0xFF) << 8) | (decoded[1] & 0xFF);
				byte[] encKey = Arrays.copyOfRange(decoded, 2, encKeyLength + 2);
				int ivLength = ((decoded[encKeyLength + 2] & 0xFF) << 8) | (decoded[encKeyLength + 3] & 0xFF);
				byte[] iv = Arrays.copyOfRange(decoded, encKeyLength + 4, encKeyLength + ivLength + 4);
				
				Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
		        rsa.init(Cipher.DECRYPT_MODE, key, new OAEPParameterSpec(
		        	"SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT), random);
		        byte[] symmetricKey = rsa.doFinal(encKey);
		        
		        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(symmetricKey, "AES"), new GCMParameterSpec(128, iv), random);
				
		        int payloadStart = encKeyLength + ivLength + 4;
		        byte[] payload = Arrays.copyOfRange(decoded, payloadStart, decoded.length);
				return cipher.doFinal(payload);
			}
			catch(Exception e)
			{
				throw new SecurityException("Decrypt failed");
			}
		}
		
		public boolean verify(String signature, byte[] value, PublicKey key)
		{
			try
			{
				Signature sig = Signature.getInstance("SHA256withRSA");
				sig.initVerify(key);
				sig.update(value);
				return sig.verify(Base64.getDecoder().decode(signature));
			}
			catch(Exception e) { return false; }
		}
		
		public String sign(byte[] value, PrivateKey key)
		{
			try
			{
				Signature sig = Signature.getInstance("SHA256withRSA");
				sig.initSign(key);
				sig.update(value);
				return Base64.getEncoder().encodeToString(sig.sign());
			}
			catch(Exception e)
			{
				throw new SecurityException("Signature failed");
			}
		}
		
		/**
		 * The salt of a hash without one: the password hash refuses an empty salt. A null and an empty salt are the same,
		 * no salt, and this value is public and the same in every deployment, as no salt is.
		 */
		private static final byte[] NO_SALT = "no salt".getBytes(StandardCharsets.UTF_8);
		
		public String hash(byte[] value, byte[] salt, byte[] pepperOverride)
		{
			try
			{
				int rounds = rounds();

				// each byte becomes one char (0 to 255): PBKDF2 then encodes the chars as UTF-8, so a byte above 0x7F
				// counts as two bytes, which stays one to one: two different inputs never give the same password
				char[] password = new char[value.length];
				for( int i = 0; i < value.length; i++ ) password[i] = (char)(value[i] & 0xFF);

				PBEKeySpec spec = new PBEKeySpec(password, salt != null && salt.length > 0 ? salt : NO_SALT, rounds, 256);
				Arrays.fill(password, '\0');

				SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
				byte[] hash = skf.generateSecret(spec).getEncoded();
				spec.clearPassword();

				// apply pepper via HMAC: explicit pepper (when not empty) takes priority, then instance pepper
				byte[] effectivePepper = pepperOverride != null && pepperOverride.length > 0 ? pepperOverride : pepper;
				if( effectivePepper != null )
				{
					Mac mac = Mac.getInstance("HmacSHA256");
					mac.init(new SecretKeySpec(effectivePepper, "HmacSHA256"));
					byte[] peppered = mac.doFinal(hash);
					Arrays.fill(hash, (byte)0);
					hash = peppered;
				}
				
				return parseBinaryHex(hash);
			}
			catch(Exception e)
			{
				throw new RuntimeException("Hash failed");
			}
		}
		
		public String randomHash()
		{
			try
			{
				// 256 bits drawn directly: hashing a smaller seed would not add entropy
				byte[] hash = new byte[32];
				random.nextBytes(hash);
				return parseBinaryHex(hash);
			}
			catch(Exception e)
			{
				throw new RuntimeException("Hash failed");
			}
		}
		
		private byte[] hexArray = { '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f' };
		private String parseBinaryHex(byte[] bin)
		{
			byte[] hex = new byte[bin.length*2];
			for( int i = 0, h = 0; i < bin.length; i++ )
			{
				h = bin[i] & 0xff;
				hex[i*2] = hexArray[h >>> 4];
				hex[i*2+1] = hexArray[h & 0x0F];
			}
			return new String(hex);
		}
		
		// =========================================
		//
		// AUTHENTICATION RATE LIMITING
		//
		// =========================================

		/** the 4th consecutive failure locks, for one more minute per further failure */
		private static final int THROTTLE_FREE_FAILURES = 3;
		private static final long THROTTLE_STEP = 60_000L;
		/** the longest lock, and how long failures are remembered after the last one */
		private static final long THROTTLE_MAX = 300_000L;
		
		/** per user id: the consecutive failures, the end of the lock and the time the entry is forgotten */
		private final Map<String, Triple<Integer, Long, Long>> throttle = new ConcurrentHashMap<>();
		private final AtomicBoolean throttleTrackerActive = new AtomicBoolean(false);

		public boolean isLocked(String userId)
		{
			if( userId == null || userId.isBlank() ) return false;
			if( User.ANONYMOUS.id().equals(userId) || User.SYSTEM.id().equals(userId) ) return false;

			Triple<Integer, Long, Long> state = throttle.get(userId);
			if( state == null ) return false;

			return state.b > System.currentTimeMillis();
		}

		public void recordFailedAuthentication(String userId)
		{
			if( userId == null || userId.isBlank() ) return;
			if( User.ANONYMOUS.id().equals(userId) || User.SYSTEM.id().equals(userId) ) return;

			Manager.of(Logger.class).audit(Security.class, "Authentication failed for {}", userName(userId));

			throttle.compute(userId, (key, current) ->
			{
				long now = System.currentTimeMillis();
				// a run of failures is forgotten once its entry expired, even when the tracker did not remove it yet
				int attempts = (current == null || current.c <= now) ? 1 : current.a + 1;
				long lockUntil = 0;

				if( attempts > THROTTLE_FREE_FAILURES )
				{
					lockUntil = now + Math.min((attempts - THROTTLE_FREE_FAILURES) * THROTTLE_STEP, THROTTLE_MAX);
					Manager.of(Logger.class).audit(Security.class, "Authentication locked for {} after {} failures", userName(userId), attempts);
				}

				return Triple.of(attempts, lockUntil, now + THROTTLE_MAX);
			});

			// every entry expires, so the tracker is woken for the first one; without a timeout manager the lock still
			// applies, the expired entries are only not removed
			Timeout timeout = Manager.of(Timeout.class);
			if( timeout != null && throttleTrackerActive.compareAndSet(false, true) )
				timeout.refresh();
		}

		public void recordSuccessfulAuthentication(String userId)
		{
			if( userId == null || userId.isBlank() ) return;
			if( User.ANONYMOUS.id().equals(userId) || User.SYSTEM.id().equals(userId) ) return;
			
			Manager.of(Logger.class).audit(Security.class, "Authentication succeeded for {}", userName(userId));
			throttle.remove(userId);
		}
		
		/**
		 * The name of a user for the audit lines, its id when the user is unknown
		 */
		private static String userName(String userId)
		{
			User.Type user = Registry.of(User.class).get(userId);
			return user == null ? userId : user.name();
		}

		// =========================================
		//
		// TOKEN RELATED
		//
		// =========================================

		// the token methods log a fixed message when the token storage fails, never the error itself: a stored token
		// is named after its value, and a storage error names the path
		
		/**
		 * The tokens in use. Without token storage, this is the only copy.
		 * With a token storage, this is a cache of the tokens recently used on this node.
		 */
		private final Map<String, Token> tokens = new ConcurrentHashMap<>();

		private static Storage.Type tokenStorage()
		{
			return Registry.of(Storage.class).get(Manager.of(Config.class).get(Security.class, "token.storage").asString());
		}

		public synchronized Token generateToken(User.Type user, long validity, boolean exclusive, String... scopes)
		{
			if( user == null || user == User.ANONYMOUS || user == User.SYSTEM || scopes == null || scopes.length == 0 )
				throw new IllegalArgumentException();

			try
			{
				if( exclusive ) clearTokens(user);
				Token t = new Token(user, validity, scopes);
				Storage.Type storage = tokenStorage();
				if( storage != null ) storage.put("token/" + t.value(), t.exportWithValue());
				tokens.put(t.value(), t);
				return t;
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(Security.class, "Token not generated");
			}
			return null;
		}

		public Token authenticate(String token, boolean reset)
		{
			if( !StringUtils.isHexa(token, 64) ) return null;

			try
			{
				Storage.Type storage = tokenStorage();
				Token t = tokens.get(token);
				if( t == null && storage != null ) t = load(storage, token);
				if( t == null ) return null;

				if( !t.isValid() )
				{
					expire(storage, token);
					return null;
				}
				// the user must still exist and be active
				User.Type u = t.user();
				if( u == null || !u.active() ) return null;

				if( reset ) t.reset();
				return t;
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(Security.class, "Token not authenticated");
			}
			return null;
		}

		/**
		 * Loads a token that is not cached yet. This shares the lock with revocation so that a revoked token cannot be cached again.
		 */
		private synchronized Token load(Storage.Type storage, String token)
		{
			Token t = tokens.get(token);
			if( t != null ) return t;
			if( !storage.containsEntry("token/" + token) ) return null;

			t = new Token(storage.getData("token/" + token));
			tokens.put(token, t);
			return t;
		}

		private synchronized void expire(Storage.Type storage, String token)
		{
			tokens.remove(token);
			if( storage != null ) storage.remove("token/" + token);
		}

		public synchronized void revokeToken(Token token)
		{
			if( token == null ) return;

			try
			{
				expire(tokenStorage(), token.value());
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(Security.class, "Token revocation incomplete: the token storage failed");
			}
		}

		public synchronized void clearTokens(User.Type user)
		{
			if( user == null || user == User.ANONYMOUS || user == User.SYSTEM ) return;

			try
			{
				String id = user.id();
				Storage.Type storage = tokenStorage();

				for( Token t : new ArrayList<>(tokens.values()) )
					if( t.isFor(id) || !t.isValid() ) expire(storage, t.value());

				if( storage != null )
				{
					// each stored token on its own: one that cannot be read must not keep the others valid, and it is
					// removed, it could never authenticate anyway
					for( String token : storage.list("token/") )
					{
						try
						{
							Data m = storage.getData(token);
							if( m == null || m.isEmpty() ) continue;
							Token t = new Token(m);
							if( t.isFor(id) || !t.isValid() ) storage.remove(token);
						}
						catch(Exception e)
						{
							Manager.of(Logger.class).warning(Security.class, "Stored token removed, it cannot be read");
							try { storage.remove(token); }
							catch(Exception x) { Manager.of(Logger.class).warning(Security.class, "Stored token that cannot be read could not be removed"); }
						}
					}
				}
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(Security.class, "Tokens of the user not all cleared: the token storage failed");
			}
		}
		
		public synchronized Collection<Token> listTokens(User.Type user)
		{
			if( user == null || user == User.ANONYMOUS || user == User.SYSTEM ) return Collections.emptyList();

			try
			{
				String id = user.id();
				Storage.Type storage = tokenStorage();

				if( storage == null )
				{
					return tokens.values().stream()
						.filter(t -> t.isFor(id)) // select tokens for that user
						.map(t -> new Token(t.exportWithValue())) // create a copy
						.collect(Collectors.toList());
				}
				else
				{
					sync(storage);
					Collection<Token> tokens = new ArrayList<>();
					for( String token : storage.list("token/") )
					{
						// a stored token that cannot be read is skipped, the others are still listed
						try
						{
							Data m = storage.getData(token);
							if( m == null || m.isEmpty() ) continue;
							Token t = new Token(m);
							if( t.isFor(id) ) tokens.add(t);
						}
						catch(Exception e) { Manager.of(Logger.class).warning(Security.class, "Stored token skipped, it cannot be read"); }
					}
					return tokens;
				}
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).warning(Security.class, "Tokens of the user not listed: the token storage failed");
				return Collections.emptyList();
			}
		}

		private static long syncInterval()
		{
			return Math.max(1000, Manager.of(Config.class).get(Security.class, "token.sync").asLong());
		}

		/**
		 * Writes the tokens reset within the last sync interval to the storage and releases the others from memory.
		 * Revoked tokens are no longer cached, so they cannot be written back.
		 */
		private synchronized void sync(Storage.Type storage)
		{
			long since = System.currentTimeMillis() - syncInterval();
			for( Token t : new ArrayList<>(tokens.values()) )
			{
				if( t.notBefore() <= since ) tokens.remove(t.value());
				else if( t.isValid() ) storage.put("token/" + t.value(), t.exportWithValue());
			}
		}

		private Tracker<Void> tracker = new Tracker<Void>("Security Token Timeout Tracker")
		{
			private long nextSync = 0;
			private long nextExpiry = 0;
			public long delay()
			{
				long now = System.currentTimeMillis();
				Storage.Type storage = tokenStorage();

				if( storage != null && now >= nextSync )
				{
					try { sync(storage); }
					catch(Exception e) { Manager.of(Logger.class).warning(Security.class, "Token storage synchronization failed"); }
					nextSync = now + syncInterval();
				}
				if( now >= nextExpiry ) checkExpiry(storage, now);

				return (storage == null ? nextExpiry : Math.min(nextSync, nextExpiry)) - now;
			}

			private void checkExpiry(Storage.Type storage, long now)
			{
				AtomicLong min = new AtomicLong(300_000);

				if( storage == null )
				{
					tokens.values().removeIf((t) ->
					{
						if( t == null || !t.isValid() ) return true;
						min.set(Math.min(min.get(), t.notAfter() - now));
						return false;
					});
				}
				else
				{
					synchronized(Implementation.this)
					{
						for( String token : storage.list("token/") )
						{
							try
							{
								Data m = storage.getData(token);
								if( m == null || m.isEmpty() ) continue;
								Token t = new Token(m);
								// the cached copy holds the latest reset
								Token cached = tokens.get(t.value());
								if( cached != null ) t = cached;
								if( !t.isValid() ) expire(storage, t.value());
								else min.set(Math.min(min.get(), t.notAfter() - now));
							}
							catch(Exception e) { Manager.of(Logger.class).warning(Security.class, "Stored token not checked, it cannot be read"); }
						}
					}
				}

				if( min.get() <= 0 ) min.set(300_000);
				nextExpiry = now + min.get();
			}
		};

		/**
		 * Writes pending token activity before the node stops
		 */
		private void flush()
		{
			Storage.Type storage = tokenStorage();
			if( storage == null ) return;
			try { sync(storage); }
			catch(Exception e) { Manager.of(Logger.class).warning(Security.class, "Token activity not written before the stop: the token storage failed"); }
		}

		private final Tracker<Void> throttleTracker = new Tracker<Void>("Security Auth Throttle Tracker")
		{
			public long delay()
			{
				long now = System.currentTimeMillis();
				long shortest = Long.MAX_VALUE / 2;

				var it = throttle.entrySet().iterator();
				while( it.hasNext() )
				{
					var entry = it.next();
					Triple<Integer, Long, Long> state = entry.getValue();
					if( state.c <= now )
					{
						// a failure recorded since the read is kept
						throttle.remove(entry.getKey(), state);
						continue;
					}
					long remaining = state.c - now;
					if( remaining < shortest ) shortest = remaining;
				}

				if( shortest < Long.MAX_VALUE / 2 ) return Math.max(1, shortest);
				
				throttleTrackerActive.set(false);
				// a failure recorded during the scan saw the tracker still active and did not wake it
				if( !throttle.isEmpty() && throttleTrackerActive.compareAndSet(false, true) ) return 1;
				return Long.MAX_VALUE / 2;
			}
		};
	}
	
	/**
	 * Returns the number of password hash iterations in effect: the configured value, or 100000 when it is below 10000.
	 * The password hashes, and the snapshot key derived with the password hash, can only be computed again with the
	 * same value.
	 * @return the number of iterations the password hash uses
	 */
	public static int rounds()
	{
		int rounds = Manager.of(Config.class).get(Security.class, "hash.rounds").asInt();
		return rounds < 10_000 ? 100_000 : rounds;
	}
	
	protected Class<? extends DefaultSecurity.Implementation> defaultTarget() { return DefaultSecurity.Implementation.class; }
	protected Supplier<? extends DefaultSecurity.Implementation> defaultCreator() { return DefaultSecurity.Implementation::new; }

	@Override
	public Template<? extends Security> template()
	{
		return super.template()
			.summary("Security manager")
			.description("Security layer that manages tokens locally. "
				+ "Hash functions use PBKDF2WithHmacSHA256 with optional HMAC pepper. "
				+ "Encryption is performed using AES/GCM/NoPadding with an enforced key size of 256 bits. "
				+ "Authentication is throttled per user: the 4th consecutive failure locks the user for 1 minute, each further failure for 1 more minute, up to 5 minutes; "
				+ "the failures are forgotten 5 minutes after the last one, or at the first success.")
			.config(Security.class, new Parameter("token.storage")
				.summary("Token storage")
				.description("The name or id of the storage for access tokens. If the storage does not exist, a local temporary (ouf-of-storage) location is used instead.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue(() -> Data.empty()))
			.config(Security.class, new Parameter("token.sync")
				.summary("Token sync interval")
				.description("The interval in milliseconds at which the token activity is written to the token storage and the tokens unused since the previous interval are released from memory.")
				.format(Parameter.Format.NUMBER)
				.rule(Parameter.Rule.DIGIT)
				.optional(true)
				.defaultValue(30_000))
			.config(Security.class, new Parameter("hash.rounds")
				.summary("Hash iteration count")
				.description("The number of PBKDF2 iterations for password hashing. Higher values increase brute-force resistance but consume more CPU. Minimum: 10000 for constrained devices, recommended: 600000 for dedicated servers.")
				.format(Parameter.Format.NUMBER)
				.rule(Parameter.Rule.DIGIT)
				.optional(true)
				.defaultValue(100_000))
			.onCreate((config, instance) ->
			{
				// undocumented parameter on purpose
				// so that it does not get snapshotted and is not readdable or 
				// settable other than from here
				if( config.isMap("parameters") && !config.get("parameters").isEmpty("pepper") )
					((Implementation)instance).pepper = config.get("parameters").asString("pepper").getBytes(StandardCharsets.UTF_8);
				else
					Manager.of(Logger.class).warning(Security.class, "No hash pepper configured. Set AEONICS_SECURITY_HASH_PEPPER for production use.");
				
				// the lifecycle handlers are global: an instance replaced as the security manager before the phase does nothing
				Lifecycle.before(Lifecycle.Phase.SHUTDOWN, () -> 
				{
					if( Manager.of(Security.class) == instance ) ((Implementation)instance).flush();
				});

				if( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN )
				{
					Manager.of(Timeout.class).watch(((Implementation)instance).tracker);
					Manager.of(Timeout.class).watch(((Implementation)instance).throttleTracker);
				}
				else
				{
					Lifecycle.before(Lifecycle.Phase.RUN, Callback.once(() -> {
						if( Manager.of(Security.class) != instance ) return;
						Manager.of(Timeout.class).watch(((Implementation)instance).tracker);
						Manager.of(Timeout.class).watch(((Implementation)instance).throttleTracker);
					}));
				}
			});
	}
}

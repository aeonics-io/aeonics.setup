package aeonics.manager.impl;

import java.io.Closeable;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLHandshakeException;

import aeonics.data.Data;
import aeonics.entity.Probe;
import aeonics.manager.Config;
import aeonics.manager.Executor;
import aeonics.manager.Lifecycle;
import aeonics.manager.Executor.Task;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Network;
import aeonics.manager.Timeout;
import aeonics.manager.Timeout.Tracker;
import aeonics.manager.Network.Connection;
import aeonics.manager.Network.SecurityOptions;
import aeonics.manager.Network.Server;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.Callback;
import aeonics.util.Hardware;

public class DefaultNetwork extends Manager<Network>
{
	private static final LongAdder bytesRead = new LongAdder();
	private static final LongAdder bytesWritten = new LongAdder();
	private static final LongAdder connectionsEstablished = new LongAdder();
	
	private static class Implementation extends Network implements Closeable
	{
		// =========================================
		//
		// OVERRIDES
		//
		// =========================================
		
		public Connection client(String remoteAddress, int remotePort, SecurityOptions options) throws IOException
		{
			try{ /* wait for the background selector task to start */ initialized.await(); }
			catch(InterruptedException e) { throw new RuntimeException(e); }
			if( closed ) throw new IOException("The network manager is closed");
			
			SocketChannel channel = null;
			try
			{
				channel = SocketChannel.open();
				try { channel.setOption(StandardSocketOptions.SO_REUSEADDR, true); } catch(Exception e) { Manager.of(Logger.class).finest(Network.class, "Socket option SO_REUSEADDR could not be set for {}:{}", remoteAddress, remotePort); }
				channel.configureBlocking(false);
				
				ConnectionImplementation c = new ConnectionImplementation(this, channel, true);
				
				if( channel.connect(new InetSocketAddress(remoteAddress, remotePort)) )
					onConnectable2(c);
				else
				{
					channel.register(selector, SelectionKey.OP_CONNECT, c);
					selector.wakeup();
				}
				return (options == null ? c : securize(c, options));
			}
			catch(IOException | RuntimeException e)
			{
				// the channel is not left open, whatever the failure: the selector may be closed meanwhile
				if( channel != null ) try { channel.close(); } catch(IOException x) { e.addSuppressed(x); }
				Manager.of(Logger.class).info(Network.class, e);
				throw e;
			}
		}

		public Server server(String localAddress, int localPort, SecurityOptions options) throws IOException
		{
			try { /* wait for the background selector task to start */ initialized.await(); }
			catch(InterruptedException e) { throw new RuntimeException(e); }
			if( closed ) throw new IOException("The network manager is closed");
			
			ServerSocketChannel channel = null;
			try
			{
				channel = ServerSocketChannel.open();
				try { channel.setOption(StandardSocketOptions.SO_REUSEADDR, true); } catch(Exception e) { Manager.of(Logger.class).finest(Network.class, "Socket option SO_REUSEADDR could not be set for {}:{}", localAddress, localPort); }
				channel.bind(new InetSocketAddress(localAddress, localPort), Manager.of(Config.class).get(Network.class, "backlog").asInt());
				channel.configureBlocking(false);
				
				ServerImplementation s = new ServerImplementation(channel, options);
				
				s.key = channel.register(selector, SelectionKey.OP_ACCEPT, s);
				selector.wakeup();
				Manager.of(Logger.class).config(Network.class, "Server listening on {}:{}", localAddress, localPort);
				return s;
			}
			catch(IOException | RuntimeException e)
			{
				// the channel is not left open, whatever the failure: the selector may be closed meanwhile
				if( channel != null ) try { channel.close(); } catch(IOException x) { e.addSuppressed(x); }
				Manager.of(Logger.class).info(Network.class, e);
				throw e;
			}
		}
		
		public Connection securize(Connection unsecure, SecurityOptions options)
		{
			if( options == null || unsecure.isSecure() ) return unsecure;			
			return new SecureConnectionImplementation(unsecure, options);
		}
		
		public void refresh()
		{
			if( initialized.getCount() == 0 ) selector.wakeup();
		}
		
		/**
		 * Whether this manager is closed: its loop ends and closes every server and connection of this manager, their
		 * close handlers running on the loop thread; a new server or connection is refused
		 */
		private volatile boolean closed = false;
		
		public void close()
		{
			closed = true;
			if( initialized.getCount() == 0 ) selector.wakeup();
		}
		
		// =========================================
		//
		// HANDLERS FOR THE SELECTOR OPERATIONS
		//
		// =========================================
		
		private Selector selector;
		
		private void onAcceptable(SelectionKey key) throws Exception
		{
			if( !(key.attachment() instanceof ServerImplementation) ) throw new IllegalStateException("Invalid attachment on acceptable selection key");
			
			ServerImplementation s = (ServerImplementation) key.attachment();
			ServerSocketChannel channel = s.channel();
			
			do
			{
				// blocking the selector thread is on purpose: without free memory the whole JVM is short, so nothing may
				// enter (nor be read) until memory is freed again
				try { Hardware.RAM.waitForSpace(1024*64, 1000); }
				catch(IllegalStateException timeout) { break; /* do not accept, it will fire again later */ }
				
				SocketChannel client = channel.accept();
				if( client == null ) break;
				connectionsEstablished.increment();
				client.configureBlocking(false);
				
				ConnectionImplementation unsecure = new ConnectionImplementation(this, client, false);
				Connection secure = (s.isSecure() ? securize(unsecure, s.security()) : null);
				
				Manager.of(Executor.class).io(() -> s.onAccept().trigger(secure == null ? unsecure : secure))
					.then(() -> onConnectable2(unsecure));
			}
			while( true );
		}
		
		private void onConnectable(SelectionKey key) throws Exception
		{
			if( !(key.attachment() instanceof ConnectionImplementation) ) throw new IllegalStateException("Invalid attachment on connectable selection key");
			
			key.interestOps(key.interestOps() & ~SelectionKey.OP_CONNECT);
			ConnectionImplementation c = (ConnectionImplementation) key.attachment();
			connectionsEstablished.increment();
			onConnectable2(c);
		}
		
		private void onConnectable2(ConnectionImplementation c)
		{
			try
			{
				SocketChannel channel = c.channel();
				if( channel.isConnectionPending() ) channel.finishConnect();
				if( !channel.isConnected() ) throw new RuntimeException("Connection reset before complete.");
				
				String localAddress = ((InetSocketAddress) channel.getLocalAddress()).getAddress().getHostAddress();
				int localPort = ((InetSocketAddress) channel.getLocalAddress()).getPort();
				String remoteAddress = ((InetSocketAddress) channel.getRemoteAddress()).getAddress().getHostAddress();
				int remotePort = ((InetSocketAddress) channel.getRemoteAddress()).getPort();
				
				try { channel.setOption(StandardSocketOptions.SO_LINGER, 1); } catch(Exception e) { Manager.of(Logger.class).finest(Network.class, "Socket option SO_LINGER could not be set for {}:{} - {}:{}", localAddress, localPort, remoteAddress, remotePort); }
				try { channel.setOption(StandardSocketOptions.SO_KEEPALIVE, true); } catch(Exception e) { Manager.of(Logger.class).finest(Network.class, "Socket option SO_KEEPALIVE could not be set for {}:{} - {}:{}", localAddress, localPort, remoteAddress, remotePort); }
				
				Manager.of(Logger.class).finer(Network.class, "Connection established between {}:{} and {}:{}", localAddress, localPort, remoteAddress, remotePort);
				c.connected.countDown();
				
				// the pause state is part of the registration, so a connection paused when accepted is never read
				SelectionKey key;
				synchronized(c)
				{
					key = channel.register(selector, c.paused ? 0 : SelectionKey.OP_READ, c);
					c.key(key);
				}
				selector.wakeup();
				// the data that came before the registration is read now
				if( !c.paused ) onReadable2(c, key);
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).info(Network.class, e);
				try { c.close(); } catch(Exception ex) { /* ignore */ };
				while( c.connected.getCount() > 0 ) c.connected.countDown();
			}
		}
		
		private void onReadable(SelectionKey key) throws Exception
		{
			if( !(key.attachment() instanceof ConnectionImplementation) ) throw new IllegalStateException("Invalid attachment on readable selection key");
			
			ConnectionImplementation c = (ConnectionImplementation) key.attachment();
			
			onReadable2(c, key);
		}
		
		/**
		 * Reads a connection, one thread at a time: the selector thread and the thread that accepted it may both come.
		 * The one that finds it being read leaves: the reader empties the channel, and the selector reports what comes
		 * after again.
		 */
		private void onReadable2(ConnectionImplementation c, SelectionKey key)
		{
			if( !c.reading.tryLock() ) return;
			try { read(c, key); }
			finally { c.reading.unlock(); }
		}
		
		private void read(ConnectionImplementation c, SelectionKey key)
		{
			SocketChannel channel = c.channel();
			if( channel == null || !channel.isConnected() ) return;
			
			boolean ready = false;
			boolean full = false;
			try( TLS_Buffer bufferX = TLS_BufferPool.poll() )
			{
				ByteBuffer buffer = bufferX.get();
				do
				{
					int readCount = 0;
					try
					{
						do { readCount = channel.read(buffer); } while( readCount > 0 );
					}
					catch(Exception ex)
					{
						Manager.of(Logger.class).finest(Network.class, ex);
						readCount = -1;
					}
					
					full = (buffer.remaining() == 0);
					if( buffer.position() > 0 )
					{
						buffer.flip();
						
						Hardware.RAM.waitForSpace(buffer.limit(), 0);
						
						byte[] data = new byte[buffer.limit()]; 
						buffer.get(data);
						c.localBytesRead += data.length;
						bytesRead.add(data.length);
						c.fifo.offer(data);
						c.resetTimeout();
						buffer.clear();
						ready = true;
					}
					
					if( readCount == -1 )
					{
						// to allow half-closed connections and still allow write,
						// we do not close the connection here, instead we unregister 
						// the read selector
						key.cancel();
						
						//try { c.close(); } catch(Exception ex) { /* ignore */ };
					}
				}
				// a paused connection stops at the next buffer: what is not read yet stays with the peer
				while(full && !c.paused);
			}
			
			if( ready )
			{
				// defer the processing in the normal executor space
				Manager.of(Executor.class).normal(() -> c.onReady().trigger());
			}
		}
		
		private void onSelect(SelectionKey key)
		{
			try
			{
				if( key == null ) throw new IllegalStateException("Channel selection key is null");
				else if( !key.isValid() )
				{
					if( key.attachment() instanceof Closeable )
					{
						try { ((Closeable)key.attachment()).close(); } catch(Exception ex) { /* ignore */ };
					}
					key.attach(null);
					key.cancel();
				}
				else if( key.isAcceptable() )
				{
					onAcceptable(key);
				}
				else if( key.isConnectable() )
				{
					onConnectable(key);
				}
				else if( key.isReadable() )
				{
					onReadable(key);
				}
				else throw new IllegalStateException("Invalid selection key operation");
			}
			catch(Exception t)
			{
				if( key == null ) return;
				
				// client most likely disconnected
				Manager.of(Logger.class).finer(Network.class, t);
				if( key.attachment() instanceof Closeable )
				{
					try { ((Closeable)key.attachment()).close(); } catch(Exception ex) { /* ignore */ };
				}
				key.attach(null);
				key.cancel();
			}
		}
		
		// =========================================
		//
		// BACKGROUND TASK
		//
		// =========================================
		
		
		private final CountDownLatch initialized = new CountDownLatch(1);
		private Task<Void> task = null;
		private Task<Void> task()
		{
			return Manager.of(Executor.class).background(() ->
			{
				String threadName = Thread.currentThread().getName();
				Thread.currentThread().setName(threadName + " :: Network Manager");
				try
				{
					selector = Selector.open();
					initialized.countDown();
					
					while( !closed && !Thread.currentThread().isInterrupted() )
						selector.select(this::onSelect);
				}
				catch(Exception e)
				{
					Manager.of(Logger.class).severe(Network.class, e);
				}
				finally
				{
					// the servers and connections are closed with their close handlers, the connections no longer read
					// (the peer ended its input) included
					if( selector != null )
					{
						try
						{
							for( SelectionKey k : selector.keys() )
							{
								k.cancel();
								try
								{
									if( k.attachment() instanceof Closeable ) ((Closeable) k.attachment()).close();
									else k.channel().close();
								}
								catch(Exception e) { /* ignore */ }
							}
						}
						catch(Exception e) { /* ignore */ }
						
						try { selector.close(); } catch(Exception e) { /* ignore */ }
					}
					// the list is shared by every manager instance: only the connections of this one are closed
					for( WeakReference<ConnectionImplementation> w : cnx )
					{
						ConnectionImplementation c = w == null ? null : w.get();
						if( c != null && c.owner == this ) try { c.close(); } catch(Exception e) { /* ignore */ }
					}
					Thread.currentThread().setName(threadName);
				}
			});
		}
	}
	
	protected Class<? extends DefaultNetwork.Implementation> defaultTarget() { return DefaultNetwork.Implementation.class; }
	protected Supplier<? extends DefaultNetwork.Implementation> defaultCreator() { return DefaultNetwork.Implementation::new; }

	@Override
	public Template<? extends Network> template()
	{
		return super.template()
			.summary("Non-blocking network manager")
			.description("This network manager will keep track of all listening and established connections in a non-blocking efficient manner and will defer "
				+ "processing of reads and writes to the Execution manager. Connections can be secured with TLS.")
			.config(Network.class, new Parameter("timeout")
				.summary("Default network idle timeout")
				.description("This configuration parameter defines the period of time in milliseconds after which an idle network connection is considered inactive and should be forcibly closed. "
					+ "Data read or written is activity. A new connection gets at most 5 seconds before its first activity, or this period when shorter. A period below 10 milliseconds is raised to 10 milliseconds.")
				.rule(Parameter.Rule.DIGIT)
				.format(Parameter.Format.NUMBER)
				.optional(true)
				.defaultValue(120000))
			.onCreate((data, instance) -> 
			{
				new Probe() {}
					.template()
					.summary("Network")
					.description("This probe returns the cumulated total number of bytes read and written on the network. It also returns the cumulated number of established connections.")
					.create()
					.source(() ->
					{
						return Data.map()
							.put("read", bytesRead.longValue())
							.put("write", bytesWritten.longValue())
							.put("connect", connectionsEstablished.longValue())
							;
					})
					.name("network");
				
				if( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN )
				{
					((Implementation)instance).task = ((Implementation)instance).task();
					Manager.of(Timeout.class).watch(connectionTimeoutTracker);
				}
				else
					// the lifecycle handlers are global: an instance replaced as the network manager before the phase does not start
					Lifecycle.before(Lifecycle.Phase.RUN, Callback.once(() -> 
					{
						if( Manager.of(Network.class) != instance ) return;
						((Implementation)instance).task = ((Implementation)instance).task();
						Manager.of(Timeout.class).watch(connectionTimeoutTracker);
					}));
			});
	}
	
	// =========================================
	//
	// CONNECTION / SECURE CONNECTION / SERVER
	//
	// =========================================
	
	private static class ConnectionImplementation implements Connection
	{
		ConcurrentLinkedQueue<byte[]> fifo = new ConcurrentLinkedQueue<byte[]>();
		private CountDownLatch connected = new CountDownLatch(1);
		private AtomicBoolean closed = new AtomicBoolean(false);
		private long localBytesRead = 0;
		private long localBytesWritten = 0;
		private long createdAt = System.currentTimeMillis();
		
		/**
		 * The network manager this connection belongs to: closing that manager closes it
		 */
		private final Implementation owner;
		
		public ConnectionImplementation(Implementation owner, SocketChannel channel, boolean clientMode)
		{
			this.owner = owner;
			this.channel.set(channel);
			this.clientMode = clientMode;
			cnx.add(new WeakReference<>(this));
			
			created = System.currentTimeMillis();
			firstActivity();
			Manager.of(Timeout.class).refresh();
		}
		
		public void close() throws IOException 
		{
			if( !closed.compareAndSet(false, true) ) return;
			
			try
			{
				SelectableChannel c = channel.getAndSet(null);
				if( c != null ) c.close();
			}
			catch(Exception e)
			{
				/* noop */
			}
			finally
			{
				onClose().trigger();
			}
		}

		private Callback<Void, Connection> onReady = new Callback<>(this);
		public Callback<Void, Connection> onReady() { return onReady; }

		public byte[] next() { return fifo.poll(); }
		
		public boolean hasNext() { return !fifo.isEmpty(); }
		
		volatile boolean paused = false;
		
		/**
		 * Held while the connection is read
		 */
		final ReentrantLock reading = new ReentrantLock();
		private SelectionKey key = null;
		
		/**
		 * Sets the selection key once the channel is registered, and applies a pause requested before.
		 * @param value the read selection key
		 */
		synchronized void key(SelectionKey value)
		{
			key = value;
			if( paused ) interest(false);
		}
		
		/**
		 * Adds or removes the read interest of the selection key, if any. A key canceled by a closed or half-closed
		 * channel is left alone.
		 * @param read whether the channel is read
		 */
		private void interest(boolean read)
		{
			SelectionKey k = key;
			if( k == null ) return;
			try
			{
				if( read )
				{
					k.interestOps(k.interestOps() | SelectionKey.OP_READ);
					k.selector().wakeup();
				}
				else
					k.interestOps(k.interestOps() & ~SelectionKey.OP_READ);
			}
			catch(CancelledKeyException e) { /* the channel is not read any more */ }
		}
		
		public synchronized void pause()
		{
			if( paused || closed.get() ) return;
			paused = true;
			interest(false);
		}
		
		public void resume()
		{
			if( closed.get() ) return;
			synchronized(this)
			{
				if( paused )
				{
					paused = false;
					interest(true);
				}
			}
			if( !fifo.isEmpty() )
				Manager.of(Executor.class).normal(() -> onReady().trigger());
		}

		public void write(ByteBuffer data)
		{
			try
			{
				if( closed.get() ) throw new IOException("Connection closed");
				try { 
					while( !closed.get() && !connected.await(1, TimeUnit.MILLISECONDS) )
						; // wait for connected unless it is closed
				}
				catch(InterruptedException e) { throw new RuntimeException(e); }
				if( closed.get() ) throw new IOException("Connection closed");
					
				SocketChannel c = channel();
				if( c == null ) throw new IllegalStateException("Connection is not established");
				
				synchronized(c)
				{
					int count = 0;
					while( data.hasRemaining() )
					{
						count = c.write(data);
						if( count == 0 )
						{
							/* In this case, we should ideally have the WRITE selector that tell us when the channel is ready
							 * but this is cumbersome to keep track and wait/signal this. So instead we add a fixed delay.
							 * This is not good for latency, but easier to manage.
							 */
							LockSupport.parkNanos(1_000_000);
						}
						else
						{
							localBytesWritten += count;
							bytesWritten.add(count);
							resetTimeout();
						}
					}
				}
			}
			catch(IOException e)
			{
				try { close(); } catch(Exception ioe) { /* ignore */ }
				throw new RuntimeException(e);
			}
		}

		private Callback<Void, Connection> onClose = new Callback<>(this);
		public Callback<Void, Connection> onClose() { return onClose; }
		
		private AtomicReference<SocketChannel> channel = new AtomicReference<>();
		public SocketChannel channel() { return channel.get(); }
		
		private boolean clientMode;
		public boolean isClientMode() { return clientMode; }

		public boolean isSecure() { return false; }
		
		public void timeout(long ms)
		{
			ttl = Math.max(ms, 10);
			// before any activity, the time to the first activity follows the new timeout; an activity that comes
			// meanwhile is kept (it marks itself active before it records its time)
			if( !active )
			{
				firstActivity();
				if( active ) lastActivity = System.currentTimeMillis();
			}
			Manager.of(Timeout.class).refresh();
		}
		
		/**
		 * Limits the time to the first activity to 5 seconds, or the timeout when shorter, by moving the last activity
		 * back from the creation of the connection
		 */
		private void firstActivity() { lastActivity = created - Math.max(0, ttl-5000); }
		
		public String clientIp()
		{
			try
			{
				if( isClientMode() )
					return ((InetSocketAddress) channel.get().getLocalAddress()).getAddress().getHostAddress();
				else
					return ((InetSocketAddress) channel.get().getRemoteAddress()).getAddress().getHostAddress();
			}
			catch(Exception e) { return "undefined"; }
		}
		
		public String serverIp()
		{
			try
			{
				if( isServerMode() )
					return ((InetSocketAddress) channel.get().getLocalAddress()).getAddress().getHostAddress();
				else
					return ((InetSocketAddress) channel.get().getRemoteAddress()).getAddress().getHostAddress();
			}
			catch(Exception e) { return "undefined"; }
		}
		
		public String alpn() { return ""; }
		
		public String sni() { return ""; }
		
		public boolean active() { return !closed.get(); }
		
		public String toString()
		{
			try
			{
				SocketChannel channel = this.channel.get();
				InetSocketAddress a = (channel == null ? null : isClientMode() ? (InetSocketAddress) channel.getLocalAddress() : (InetSocketAddress) channel.getRemoteAddress());
				InetSocketAddress b = (channel == null ? null : isClientMode() ? (InetSocketAddress) channel.getRemoteAddress() : (InetSocketAddress) channel.getLocalAddress());
				
				return
					(isSecure() ? "Secure " : "Unsecure ") +
					(isClientMode() ? "client" : "server") + " connection, " +
					(active() ? channel == null ? "unbounded " : 
						(a == null || a.getAddress() == null ? "[no-ip]" : a.getAddress() + ":" + a.getPort()) + 
						(isClientMode() ? " -OUT-> " : " -IN-> ") + 
						(b == null || b.getAddress() == null ? "[no-ip]" : b.getAddress() + ":" + b.getPort())
						: "closed") + ", " +
					"open at " + createdAt + ", sni '" + sni() + "', read " + localBytesRead + ", write " + localBytesWritten + 
					", last " + lastActivity + ", ttl " + ttl +
					", id " + hashCode()
					;
			} catch(Exception e)
			{
				return 
					(isSecure() ? "Secure " : "Unsecure ") +
					(isClientMode() ? "client" : "server") + " connection, " +
					(active() ? "unsettled" : "closed") + ", " +
					"open at " + createdAt + ", sni '" + sni() + "', read " + localBytesRead + ", write " + localBytesWritten + 
					", last " + lastActivity + ", ttl " + ttl +
					", id " + hashCode()
					;
			}
		}
		
		private volatile long lastActivity = System.currentTimeMillis();
		
		public void resetTimeout()
		{
			active = true;
			lastActivity = System.currentTimeMillis();
		}
		
		/**
		 * When the connection was created
		 */
		private final long created;
		
		/**
		 * Whether the connection had any activity yet
		 */
		private volatile boolean active = false;
		
		private long ttl = Math.max(Manager.of(Config.class).get(Network.class, "timeout").asLong(), 10);
	}
	
	private static class SecureConnectionImplementation implements Connection
	{
		private ConcurrentLinkedQueue<byte[]> fifo = new ConcurrentLinkedQueue<byte[]>();
		private Connection source;
		private SSLEngine ssl;
		
		private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);

		public SecureConnectionImplementation(Connection source, SecurityOptions options)
		{
			this.source = source; 
			this.source.onClose().then(Callback.once((x, c) -> this.onClose().trigger()));
			this.source.onReady().then((x, c) -> this.read());
			
			ssl = Network.sslEngine(options, source.isClientMode());
			if( source.isClientMode() )
			{
				try { handshake(null); }
				catch(Exception e) { throw new RuntimeException(e); }
			}
		}
		
		private void handshake(ByteBuffer read) throws Exception
		{
			SSLEngineResult status = null;

			handshakeloop: while( true )
			{
				HandshakeStatus step = (status == null ? ssl.getHandshakeStatus() : status.getHandshakeStatus());
				switch( step )
				{
					case NOT_HANDSHAKING:
					{
						if( read != null && status == null ) // this is the first CLIENT_HELLO packet
						{
							status = ssl.unwrap(read, EMPTY);
							break;
						}
						// else continue to FINISHED
					}
					case FINISHED:
					{
						if( ssl.getSession() == null )
							throw new SSLHandshakeException("Handshake failed");
						
						// prevent rejoin session because it keeps a cache for almost never used rejoin
						if( ssl.getSession().isValid() )
							ssl.getSession().invalidate();
						handshakeComplete.set(true);
						
						if( reading.get() )
							read3(); // continue with remaining buffer
						else
							read(); // re-acquire read lock
						
						Manager.of(Executor.class).normal(this::processBufferedWrites);
						return;
					}
					case NEED_TASK:
					{
						Runnable task;
						while((task = ssl.getDelegatedTask()) != null )
							task.run();
						status = null;
						break;
					}
					case NEED_WRAP:
					{
						// every wrap and its send hold the write lock, so that records reach the wire in sequence
						writing.lock();
						try( TLS_Buffer encrypted = TLS_BufferPool.poll() )
						{
							status = ssl.wrap(EMPTY, encrypted.get());
							source.write(encrypted.get().flip());
						}
						finally { writing.unlock(); }
						break;
					}
					case NEED_UNWRAP:
					case NEED_UNWRAP_AGAIN:
					{
						if( read == null || !read.hasRemaining() )
							break handshakeloop;
						
						int position = read.position();
						status = ssl.unwrap(read, EMPTY);
						
						if( position == read.position() && read.hasRemaining() ) // we need more data
							break handshakeloop;
						break;
					}
					default: throw new SSLHandshakeException("Unsupported handshake status: " + ssl.getHandshakeStatus());
				}
			}
		}
		
		AtomicBoolean handshakeComplete = new AtomicBoolean(false);
		private final ConcurrentLinkedDeque<ByteBuffer> writeBuffer = new ConcurrentLinkedDeque<>();

		/**
		 * Drains everything that was deferred while the handshake was in progress. Holds {@link #writing} for the
		 * whole drain so a concurrent {@link #write(ByteBuffer)} cannot slip a later buffer onto the wire in front
		 * of the ones queued here.
		 */
		private void processBufferedWrites()
		{
			writing.lock();
			try
			{
				ByteBuffer out;
				while( handshakeComplete.get() )
				{
					out = writeBuffer.poll();
					if( out == null ) return;
					// bypass write() so the queue-ahead check does not push this straight back onto the queue
					writeNow(out);
				}
			} finally { writing.unlock(); }
		}

		/**
		 * Closes the connection once what was written before is sent: the writes deferred during a handshake go
		 * out first, then the close_notify. A write blocked on a peer that does not read holds the write lock, and only
		 * closing the connection releases it: the close waits for that lock for one second at most, and the
		 * close_notify is a single attempt. A flush to a peer that does not read ends with the idle timeout of the
		 * connection, so the close completes within that timeout.
		 */
		public void close() throws IOException
		{
			try
			{
				if( writing.tryLock(1, TimeUnit.SECONDS) )
				{
					try
					{
						processBufferedWrites();
						writeBuffer.clear();
						
						ssl.closeOutbound();
						try( TLS_Buffer buffer = TLS_BufferPool.poll() )
						{
							while( !ssl.isOutboundDone() )
								if( ssl.wrap(EMPTY, buffer.get()).bytesProduced() == 0 ) break;
							ByteBuffer notify = buffer.get().flip();
							SocketChannel c = source instanceof ConnectionImplementation ? ((ConnectionImplementation)source).channel() : null;
							if( c != null && notify.hasRemaining() )
								synchronized(c) { c.write(notify); }
						}
					}
					finally { writing.unlock(); }
				}
			}
			catch(Exception e) { /* the connection closes anyway */ }
			finally { source.close(); }
		}

		public boolean isSecure() { return true; }

		public boolean isClientMode() { return source.isClientMode(); }

		private Callback<Void, Connection> onReady = new Callback<>(this);
		public Callback<Void, Connection> onReady() { return onReady; }

		public byte[] next() { return fifo.poll(); }
		
		public boolean hasNext() { return !fifo.isEmpty(); }
		
		// the encrypted connection is paused: what is already read is still decrypted, a read in progress may still add some
		public void pause() { source.pause(); }
		
		public void resume()
		{
			if( !active() ) return;
			source.resume();
			if( !fifo.isEmpty() )
				Manager.of(Executor.class).normal(() -> onReady().trigger());
		}

		AtomicBoolean reading = new AtomicBoolean(false);
		TLS_Buffer encrypted = null;

		private void read()
		{
			// this is step one : we set the reading flag to true
			// then call read2()
			// then reset the reading flag to false
			while( source.hasNext() )
			{
				if (!reading.compareAndSet(false, true)) return;
				try
				{
					read2();
				}
				catch(SSLHandshakeException e)
				{
					Manager.of(Logger.class).finest(Network.class, "Handshake failed. {}", e.getMessage());
					try { close(); } catch(Exception x) { /* ignore */ }
				}
				catch(Exception e)
				{
					Manager.of(Logger.class).fine(Network.class, e);
					try { close(); } catch(Exception x) { /* ignore */ }
				}
				finally
				{
					reading.set(false);
				}
			}
		}
		
		/**
		 * Returns the encrypted buffer to the shared pool and drops our reference to it. Clearing the field is what
		 * makes this safe: the pool may hand the buffer to another connection immediately, so a stale reference here
		 * would let two connections read and write the same 64KB buffer.
		 */
		private void releaseEncrypted()
		{
			TLS_Buffer buffer = encrypted;
			encrypted = null;
			if( buffer != null ) buffer.close();
		}

		private void read2() throws Exception
		{
			// this is step two : we read all data and fill the encrypted buffer
			// then call read3()
			// then advertise if we published anything (ready)

			for( byte[] data = source.next(); data != null; data = source.next() )
			{
				if( encrypted == null ) encrypted = TLS_BufferPool.poll();

				// maybe we cannot fit all data in the encrypted buffer
				// so put what we can now. IN ALL CASES, either we can fit all data,
				// or it will free some space after unwrap and we can fit the remaining data.

				boolean partial = false;
				int mark = 0;
				do
				{
					int limit = encrypted.get().remaining();
					int max = Math.min(limit, data.length - mark);
					encrypted.get().put(data, mark, max);
					mark += max;
					partial = mark < data.length;

					encrypted.get().flip(); // switch to read mode
					if( !read3() ) // encrypted gets back as read mode
					{
						releaseEncrypted();
						return;
					}
					encrypted.get().compact(); // switch to write mode
				} while( partial );
			}

			// the buffer only has to survive between calls while it holds the head of a TLS record that was split
			// across reads. Once every record has been consumed it is dead weight, so give it back rather than pin
			// 64KB per connection for as long as the connection lives.
			if( encrypted != null && encrypted.get().position() == 0 )
				releaseEncrypted();
		}
		
		private boolean read3() throws Exception
		{
			// handshake() reaching FINISHED calls back in here, and by then the reader may already have handed the
			// buffer back: there is simply nothing buffered to unwrap yet
			if( encrypted == null ) return true;

			if( !handshakeComplete.get() )
			{
				handshake(encrypted.get());
				return true;
			}
			
			// this is step three : we do the unwrap
			boolean wasok = false;
			do
			{
				if( !encrypted.get().hasRemaining() ) break;
				
				wasok = false;
				
				try( TLS_Buffer decrypted = TLS_BufferPool.poll() )
				{
					SSLEngineResult status = ssl.unwrap(encrypted.get(), decrypted.get());

					// handshake tasks and answers can happen at any time; the unwrap status is kept for the data below
					HandshakeStatus handshake = status.getHandshakeStatus();
					if( handshake == HandshakeStatus.NEED_TASK )
					{
						Runnable task;
						while((task = ssl.getDelegatedTask()) != null )
							task.run();
						handshake = ssl.getHandshakeStatus();
					}
					while( handshake == HandshakeStatus.NEED_WRAP )
					{
						// every wrap and its send hold the write lock, so that records reach the wire in sequence
						writing.lock();
						try( TLS_Buffer encrypted = TLS_BufferPool.poll() )
						{
							SSLEngineResult wrapped = ssl.wrap(EMPTY, encrypted.get());
							source.write(encrypted.get().flip());
							if( wrapped.bytesProduced() == 0 ) break;
							handshake = wrapped.getHandshakeStatus();
						}
						finally { writing.unlock(); }
					}
					
					switch( status.getStatus() )
					{
						case BUFFER_UNDERFLOW: // not enough input data
						{
							break;
						}
						case OK: // frame is ok
						{
							wasok = true;
							decrypted.get().flip();
							if( decrypted.get().hasRemaining() )
							{
								byte[] d = new byte[decrypted.get().remaining()]; 
								decrypted.get().get(d);
								fifo.offer(d);
							}
							decrypted.get().clear();

							// trigger in the normal executor space
							Manager.of(Executor.class).normal(() -> onReady().trigger());
							
							// loop to check for another frame
							break;
						}
						case BUFFER_OVERFLOW: // not enough space in output buffer
						{
							// This is not possible because we sized the buffer based on max SSL frame size
							throw new IllegalStateException("Unexpected large frame size");
						}
						default:
						case CLOSED:
						{
							return false; // nothing more
						}
					}
				} // return decrypted buffer to the pool
			} while( wasok );
			
			return true;
		}
		
		private final ReentrantLock writing = new ReentrantLock(true);

		/**
		 * {@inheritDoc}
		 * <p>Data written before the handshake completes is deferred to {@link #writeBuffer} and flushed later by
		 * {@link #processBufferedWrites()}. A write is deferred while that queue is still draining too: the handshake
		 * marks itself complete before the drain is scheduled, so without that check a write landing in the gap would
		 * overtake the buffers already waiting and the peer would receive the stream out of order.</p>
		 */
		public void write(ByteBuffer data)
		{
			writing.lock();

			try
			{
				if( !handshakeComplete.get() || !writeBuffer.isEmpty() )
				{
					if( data.hasRemaining() ) writeBuffer.addLast(copyOf(data));
					return;
				}

				writeNow(data);
			}
			finally
			{
				writing.unlock();
			}
		}

		/**
		 * Encrypts and emits the data immediately. The caller must hold {@link #writing} and must have established
		 * that nothing is queued ahead of this buffer.
		 * @param data the plain text to encrypt and write
		 */
		private void writeNow(ByteBuffer data)
		{
			while( data.hasRemaining() )
			{
				if( !handshakeComplete.get() )
				{
					// a renegotiation started part way through: the rest of this buffer precedes anything already
					// queued behind it, so it goes back to the front rather than the tail
					writeBuffer.addFirst(copyOf(data));
					return;
				}

				try
				{
					try (TLS_Buffer buffer = TLS_BufferPool.poll() )
					{
						ByteBuffer encrypted = buffer.get();
						SSLEngineResult result = ssl.wrap(data, encrypted);

						if( result.getStatus() != SSLEngineResult.Status.OK )
							throw new IllegalStateException("Invalid SSLEngine state in wrap : " + result.getStatus());

						source.write(encrypted.flip());

						if( result.getHandshakeStatus() != HandshakeStatus.FINISHED && result.getHandshakeStatus() != HandshakeStatus.NOT_HANDSHAKING )
						{
							handshakeComplete.set(false);
							handshake(null);
							continue;
						}
					}
				}
				catch(Exception e) { throw new RuntimeException(e); }
			}
		}

		/**
		 * Drains the remaining bytes into a private buffer. {@link Connection#write(ByteBuffer)} is contractually
		 * synchronous, so the caller may recycle its buffer the moment we return and anything we defer must be a copy.
		 * @param data the buffer to drain
		 * @return a new buffer holding the drained bytes, ready to read
		 */
		private static ByteBuffer copyOf(ByteBuffer data)
		{
			return ByteBuffer.allocate(data.remaining()).put(data).flip();
		}

		public Callback<Void, Connection> onClose() { return source.onClose(); }
		
		public void timeout(long ms) { source.timeout(ms); }
		
		public String clientIp() { return source.clientIp(); }
		
		public String serverIp() { return source.serverIp(); }
		
		public String alpn()
		{
			if( ssl == null ) return "";
			return Objects.requireNonNullElse(ssl.getApplicationProtocol(), "");
		}
		
		public String sni()
		{
			if( ssl == null ) return "";
			
			if( ssl.getSession() instanceof ExtendedSSLSession )
			{
				List<SNIServerName> sni = ((ExtendedSSLSession)ssl.getSession()).getRequestedServerNames();
				if( sni == null || sni.isEmpty() )
					return "";
				
				for( SNIServerName s : sni )
				{
					if( !(s instanceof SNIHostName) ) continue;
					return ((SNIHostName)s).getAsciiName();
				}
			}
			return "";
		}
		
		public boolean active() { return source.active(); }
		
		public String toString() 
		{
			if( this.source == null ) return super.toString();
			if( !(this.source instanceof ConnectionImplementation) )
				return this.source.toString();
			
			ConnectionImplementation x = (ConnectionImplementation) this.source;
			try
			{
				SocketChannel channel = x.channel.get();
				InetSocketAddress a = (channel == null ? null : isClientMode() ? (InetSocketAddress) channel.getLocalAddress() : (InetSocketAddress) channel.getRemoteAddress());
				InetSocketAddress b = (channel == null ? null : isClientMode() ? (InetSocketAddress) channel.getRemoteAddress() : (InetSocketAddress) channel.getLocalAddress());
				
				return
					(isSecure() ? "Secure " : "Unsecure ") +
					(isClientMode() ? "client" : "server") + " connection, " +
					(active() ? channel == null ? "unbounded " : 
						(a == null || a.getAddress() == null ? "[no-ip]" : a.getAddress() + ":" + a.getPort()) + 
						(isClientMode() ? " -OUT-> " : " -IN-> ") + 
						(b == null || b.getAddress() == null ? "[no-ip]" : b.getAddress() + ":" + b.getPort())
						: "closed") + ", " +
					"open at " + x.createdAt + ", sni '" + sni() + "', read " + x.localBytesRead + ", write " + x.localBytesWritten + 
					", last " + x.lastActivity + ", ttl " + x.ttl +
					", id " + hashCode()
					;
			} catch(Exception e)
			{
				return 
					(isSecure() ? "Secure " : "Unsecure ") +
					(isClientMode() ? "client" : "server") + " connection, " +
					(active() ? "unsettled" : "closed") + ", " +
					"open at " + x.createdAt + ", sni '" + sni() + "', read " + x.localBytesRead + ", write " + x.localBytesWritten + 
					", last " + x.lastActivity + ", ttl " + x.ttl +
					", id " + hashCode()
					;
			}
		}
	}
	
	private static class ServerImplementation implements Server
	{
		public ServerImplementation(ServerSocketChannel channel, SecurityOptions security)
		{
			this.channel.set(channel);
			this.security = security;
		}
		
		private final AtomicBoolean closed = new AtomicBoolean(false);
		
		/**
		 * The registration of this server with the selector
		 */
		private volatile SelectionKey key = null;
		
		public void close() throws IOException
		{
			if( !closed.compareAndSet(false, true) ) return;
			try
			{
				SelectableChannel c = channel.getAndSet(null);
				if( c != null ) c.close();
			}
			finally
			{
				// the system frees the port of a registered channel at the next selection: wake the selector for it
				SelectionKey k = key;
				if( k != null ) k.selector().wakeup();
				onClose().trigger();
			}
		}

		private Callback<Connection, Server> onAccept = new Callback<>(this);
		public Callback<Connection, Server> onAccept() { return onAccept; }

		private Callback<Void, Server> onClose = new Callback<>(this);
		public Callback<Void, Server> onClose() { return onClose; }
		
		private AtomicReference<ServerSocketChannel> channel = new AtomicReference<>();
		public ServerSocketChannel channel() { return channel.get(); }
		
		private SecurityOptions security = null;
		public SecurityOptions security() { return security; }
		
		public boolean isSecure() { return security() != null; }
	}
	
	// =========================================
	//
	// TIMEOUT TRACKER
	//
	// =========================================
	
	private static final Queue<WeakReference<ConnectionImplementation>> cnx = new ConcurrentLinkedQueue<WeakReference<ConnectionImplementation>>();
	private static final Tracker<Void> connectionTimeoutTracker = new Tracker<Void>("Network Connection Timeout Tracker")
	{
		public long delay()
		{
			long max = Math.max(10_000, Manager.of(Config.class).get(Network.class, "timeout").asLong());
			if( cnx.isEmpty() ) return max;
			
			long shortest = max;
			
			for( WeakReference<ConnectionImplementation> w : cnx )
			{
				if( w == null ) continue;
				ConnectionImplementation c = w.get();
				if( c == null || !c.active() ) { cnx.remove(w); continue; }
				
				long delay = c.lastActivity + c.ttl - System.currentTimeMillis();
				if( delay <= 0 )
				{
					try
					{
						SocketChannel channel = c.channel();
						String localAddress = ((InetSocketAddress) channel.getLocalAddress()).getAddress().getHostAddress();
						int localPort = ((InetSocketAddress) channel.getLocalAddress()).getPort();
						String remoteAddress = ((InetSocketAddress) channel.getRemoteAddress()).getAddress().getHostAddress();
						int remotePort = ((InetSocketAddress) channel.getRemoteAddress()).getPort();
						
						if( c.isClientMode() )
							Manager.of(Logger.class).fine(Network.class, "Timeout for connection {}:{} -> {}:{}", localAddress, localPort, remoteAddress, remotePort);
						else
							Manager.of(Logger.class).fine(Network.class, "Timeout for connection {}:{} -> {}:{}", remoteAddress, remotePort, localAddress, localPort);
						c.close();
					}
					catch(Exception e)
					{
						// retry force close
						try { c.close(); } catch(Exception e2) { /* noop */ }
					}
					
					cnx.remove(w);
					continue;
				}
				else if( delay < shortest ) shortest = delay;
			}
			
			return Math.max(10, shortest);
		}
	};
			
	// =========================================
	//
	// SHARED BYTEBUFFER POOL FOR TLS
	//
	// =========================================
	
	private static class TLS_BufferPool
	{
		private static Deque<TLS_Buffer> pool = new ConcurrentLinkedDeque<>();
		
		static void offer(TLS_Buffer buffer) { buffer.get().clear(); pool.offerFirst(buffer); }
		
		private static AtomicBoolean initialized = new AtomicBoolean(false);
		
		static TLS_Buffer poll()
		{
			if( initialized.compareAndSet(false, true) )
				Manager.of(Timeout.class).watch(tracker);
			
			TLS_Buffer buffer = pool.pollFirst();
			if( buffer == null ) return new TLS_Buffer();
			else
			{
				buffer.idle = System.currentTimeMillis();
				return buffer;
			}
		}
		
		// this is a fake timeout tracker because it will never expire.
		// instead, we perform the cleanup logic directly here because it is cheap
		private static Tracker<Void> tracker = new Tracker<Void>("Network Buffer Idle Tracker")
		{
			private long max = 60_000; // 1min
			public long delay()
			{
				if( pool.isEmpty() ) return max;
				
				// by design, the last element of the queue is the oldest
				Iterator<TLS_Buffer> i = pool.descendingIterator();
				while( i.hasNext() )
				{
					TLS_Buffer buffer = i.next();
					if( buffer == null ) continue;
					
					// expired item, remove it
					if( (System.currentTimeMillis() - buffer.idle) >= max ) { i.remove(); continue; }
					
					// otherwise come back later
					return Math.max(1, (buffer.idle + max) - System.currentTimeMillis());
				}
				return max;
			}
		};
	}
	
	private static class TLS_Buffer implements AutoCloseable, Supplier<ByteBuffer>
	{
		private static final int BUFFER_SIZE = 1024*64; // default TCP packet size
		private long idle = System.currentTimeMillis();
		private ByteBuffer buffer;
		public TLS_Buffer()
		{
			Hardware.RAM.waitForSpace(BUFFER_SIZE, 1000);
			
			// RFC 2246 (section 6.2. 2) : max size of plain text data is 16KB
			// when encrypted it can be higher, so we use 64KB to be sure
			buffer = ByteBuffer.allocate(BUFFER_SIZE);
		}
		
		public ByteBuffer get() { return buffer; }
		public void close()
		{
			idle = System.currentTimeMillis();
			TLS_BufferPool.offer(this);
		}
	}
}

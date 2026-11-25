package main;

import action.ActionDefinition;
import action.ActionEngine;
import action.ActionEngine.Code;
import action.ActionParser;
import action.ActionValidationException;
import action.CancelActionParser;
import action.ChannelCatalog;
import action.LegacyIdleDefinition;
import action.LegacyMotionAdapter;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.json.JSONObject;
import utils.SpeechPlayer;
import utils.StreamingAudioPlayer;

public class TCPServer {
	interface ListenerFactory {
		ServerSocket open() throws IOException;
	}

	interface Wav {
		void play(byte[] bytes) throws IOException;
		void stop() throws IOException;
	}

	private static final Logger LOG = Logger.getLogger(TCPServer.class.getName());
	private static final Wav SPEECH = new Wav() {
		@Override public void play(byte[] bytes) throws IOException { SpeechPlayer.play(bytes); }
		@Override public void stop() { SpeechPlayer.stop(); }
	};

	private static final int MAX_COMMAND_BYTES = 64;
	private static final byte[] PLAY_ACTION = "play_action_v2".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] CANCEL_ACTION = "cancel_action_v2".getBytes(StandardCharsets.US_ASCII);
	private static final String AUDIO_STREAM_COMMAND = "audio_stream_v1";
	private static final int AUDIO_STREAM_QUEUE_CAPACITY = 25;
	private static final long AUDIO_STREAM_OFFER_TIMEOUT_MS = 20L;
	private static final long AUDIO_STREAM_BARRIER_TIMEOUT_MS = 5000L;
	private static final int AUDIO_STREAM_MAX_RECORD_BYTES = 961;

	private static final int RECORD_START = 0x01;
	private static final int RECORD_DATA = 0x02;
	private static final int RECORD_END = 0x03;
	private static final int RECORD_CANCEL = 0x04;
	private static final int RESPONSE_STATUS = 0x80;
	private static final int RESPONSE_ERROR = 0x81;
	private static final int STATUS_CONNECTION_READY = 0x01;
	private static final int STATUS_STARTED = 0x02;
	private static final int STATUS_ENDED = 0x03;
	private static final int STATUS_CANCELLED = 0x04;
	private static final int ERROR_BUSY = 0x01;
	private static final int ERROR_PROTOCOL = 0x02;
	private static final int ERROR_AUDIO = 0x03;
	private static final int ERROR_QUEUE_OVERFLOW = 0x04;
	private final InetSocketAddress address;
	private final ListenerFactory listenerFactory;
	private final ActionEngine engine;
	private final ChannelCatalog catalog;
	private final LegacyMotionAdapter motion;
	private final ActionParser actionParser;
	private final Wav wav;
	private final StreamingAudioPlayer audioStreamingPlayer;

	private final Object gate = new Object();
	private final ExecutorService handlers = Executors.newCachedThreadPool();
	private final Set<Socket> connections = new LinkedHashSet<>();
	private ServerSocket listener;
	private boolean serving;
	private boolean stopping;
	private boolean transportDetached;
	private int directHandlers;

	public TCPServer(int port) {
		this(port, defaultAudio());
	}

	TCPServer(int port, StreamingAudioPlayer audioStreamingPlayer) {
		this(new InetSocketAddress(port), ServerSocket::new, null, null, SPEECH, audioStreamingPlayer);
	}

	TCPServer(int port, ActionEngine engine, ChannelCatalog catalog) {
		this(new InetSocketAddress(port), ServerSocket::new,
				Objects.requireNonNull(engine, "engine"), Objects.requireNonNull(catalog, "catalog"),
				SPEECH, defaultAudio());
	}

	TCPServer(InetSocketAddress address, ListenerFactory listenerFactory, ActionEngine engine,
			ChannelCatalog catalog, Wav wav, StreamingAudioPlayer audioStreamingPlayer) {
		if ((engine == null) != (catalog == null)) {
			throw new IllegalArgumentException("Motion needs both an Engine and a channel catalog.");
		}
		this.address = Objects.requireNonNull(address, "address");
		this.listenerFactory = Objects.requireNonNull(listenerFactory, "listenerFactory");
		this.engine = engine;
		this.catalog = catalog;
		this.motion = catalog == null ? null : new LegacyMotionAdapter(catalog);
		this.actionParser = catalog == null ? null : ActionParser.forCatalog(catalog);
		this.wav = Objects.requireNonNull(wav, "wav");
		if (audioStreamingPlayer == null) {
			throw new IllegalArgumentException("Audio streaming player must not be null.");
		}
		this.audioStreamingPlayer = audioStreamingPlayer;
	}

	private static StreamingAudioPlayer defaultAudio() {
		return new StreamingAudioPlayer(AUDIO_STREAM_QUEUE_CAPACITY,
				AUDIO_STREAM_OFFER_TIMEOUT_MS, AUDIO_STREAM_BARRIER_TIMEOUT_MS);
	}

	/** Runs on the application owner thread. The owner closes a published listener
	 * on every exit, including failed bind and unexpected accept failure.
	 */
	void serve(Runnable ready) throws IOException {
		synchronized (gate) {
			if (stopping) return;
			if (serving) throw new IllegalStateException("TCP server already started");
			serving = true;
		}

		ServerSocket bound = listenerFactory.open();
		boolean published;
		synchronized (gate) {
			published = !stopping;
			if (published) listener = bound;
		}
		if (!published) {
			bound.close();
			return;
		}

		try { bound.bind(address); }
		catch (SocketException ex) {
			if (!isStopping() || !bound.isClosed()) throw ex;
			return;
		}
		// A stop recorded during bind suppresses readiness. The observer runs outside gate.
		if (isStopping()) return;
		ready.run();
		while (!isStopping()) {
			Socket socket;
			try { socket = bound.accept(); }
			catch (SocketException ex) {
				if (!isStopping() || !bound.isClosed()) throw ex;
				return;
			}
			registerAccepted(socket);
		}
	}

	private void registerAccepted(Socket socket) throws IOException {
		try {
			synchronized (gate) {
				if (!stopping) {
					connections.add(socket);
					handlers.execute(() -> serveAccepted(socket));
					return;
				}
			}
		} catch (RuntimeException | Error ex) {
			try { socket.close(); }
			catch (Exception closeFailure) { if (closeFailure != ex) ex.addSuppressed(closeFailure); }
			if (socket.isClosed()) {
				synchronized (gate) { connections.remove(socket); }
			}
			throw ex;
		}
		socket.close();
	}

	private void serveAccepted(Socket socket) {
		try {
			handleTracked(socket, false);
		} catch (IOException | RuntimeException ex) {
			report(ex);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			report(ex);
		}
	}

	/** Same admission/ownership rules for callers supplying a connected socket. */
	void handleConnection(Socket socket) throws IOException, InterruptedException {
		boolean admitted;
		synchronized (gate) {
			admitted = !stopping;
			if (admitted) {
				connections.add(socket);
				directHandlers++;
			}
		}
		if (admitted) handleTracked(socket, true);
		else socket.close();
	}

	private void handleTracked(Socket socket, boolean direct) throws IOException, InterruptedException {
		try (Socket owned = socket) {
			if (!isStopping()) dispatch(owned);
		} finally {
			boolean closed = socket.isClosed();
			synchronized (gate) {
				// Keep a socket whose close failed available for shutdown cleanup.
				if (closed) connections.remove(socket);
				if (direct) directHandlers--;
				gate.notifyAll();
			}
		}
	}

	private static void report(Exception failure) {
		try { LOG.log(Level.WARNING, "TCP connection failed", failure); }
		catch (RuntimeException ignored) {
			// A diagnostic handler cannot change transport cleanup or the failure.
		}
	}

	void stopAdmission() {
		synchronized (gate) { stopping = true; }
	}

	private boolean isStopping() {
		synchronized (gate) { return stopping; }
	}

	/** Close endpoints and stop task submission without joining anything. */
	void closeTransport() throws IOException {
		ServerSocket bound;
		List<Socket> active;
		synchronized (gate) {
			if (!stopping) throw new IllegalStateException("Stop TCP admission before closing transport");
			if (transportDetached) return;
			transportDetached = true;
			bound = listener;
			listener = null;
			active = new ArrayList<>(connections);
		}
		IOException failure = closeEndpoint(bound, null);
		for (Socket socket : active) {
			failure = closeEndpoint(socket, failure);
			if (socket.isClosed()) {
				synchronized (gate) { connections.remove(socket); }
			}
		}
		try { handlers.shutdown(); }
		catch (RuntimeException ex) { failure = remember(failure, new IOException("Cannot shut down TCP handlers", ex)); }
		if (failure != null) throw failure;
	}

	private static IOException closeEndpoint(Closeable endpoint, IOException failure) {
		if (endpoint != null) {
			try { endpoint.close(); }
			catch (IOException ex) { return remember(failure, ex); }
			catch (RuntimeException ex) { return remember(failure, new IOException("Cannot close TCP endpoint", ex)); }
		}
		return failure;
	}

	private static IOException remember(IOException first, IOException next) {
		if (first == null) return next;
		if (first != next) first.addSuppressed(next);
		return first;
	}

	void awaitHandlers() throws InterruptedException {
		while (!handlers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {
			// No application timeout grants permission to leave handlers running.
		}
		synchronized (gate) {
			while (directHandlers != 0) gate.wait();
		}
	}

	private void dispatch(Socket socket) throws IOException, InterruptedException {
		ServerIO io = new ServerIO(socket.getInputStream(), socket.getOutputStream());
		byte[] command = io.read(MAX_COMMAND_BYTES);
		if (command == null) return;
		if (Arrays.equals(command, PLAY_ACTION)) {
			handleAction(io, true);
			return;
		}
		if (Arrays.equals(command, CANCEL_ACTION)) {
			handleAction(io, false);
			return;
		}
		String cmd = new String(command);
		if (AUDIO_STREAM_COMMAND.equals(cmd)) {
			permitExternalIo();
			handleAudioStream(io);
			return;
		}

		try {
			switch (cmd) {
			case "play_wav":
				byte[] wavBytes = requiredBody(io);
				permitExternalIo();
				wav.play(wavBytes);
				break;
			case "stop_wav":
				permitExternalIo();
				wav.stop();
				break;
			case "play_pose":
				Optional<ActionDefinition> pose = requireMotion().parsePose(new String(requiredBody(io)));
				enqueueMotion(() -> engine.submitLegacyPose(pose)).get();
				break;
			case "play_motion":
				Optional<ActionDefinition> action = requireMotion().parseMotion(new String(requiredBody(io)));
				enqueueMotion(() -> engine.submitLegacyMotion(action)).get();
				break;
			case "play_idle_motion":
				LegacyIdleDefinition idle = requireMotion().parseIdle(new String(requiredBody(io)));
				enqueueMotion(() -> engine.startLegacyIdle(idle)).get();
				break;
			case "stop_pose":
				requireMotion();
				enqueueMotion(() -> engine.stopLegacyPose(catalog)).get();
				break;
			case "stop_motion":
				requireMotion();
				enqueueMotion(engine::stopLegacyMotion).get();
				break;
			case "stop_idle_motion":
				requireMotion();
				enqueueMotion(engine::stopLegacyIdle).get();
				break;
			case "read_axes":
				requireMotion();
				String axes = enqueueMotion(() -> engine.readLegacyAxes(catalog)).get().toString();
				io.write(axes.getBytes());
				break;
			default:
				break;
			}
		} catch (ExecutionException ex) {
			throw commandFailure(cmd, ex.getCause());
		} catch (IOException | RuntimeException ex) {
			throw commandFailure(cmd, ex);
		}
	}

	private void handleAction(ServerIO io, boolean play) throws IOException, InterruptedException {
		JSONObject response;
		try {
			response = actionResponse(io, play);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw ex;
		}
		// Admission is already decided. A failed write cannot change it or trigger a second reply.
		io.write(response.toString().getBytes(StandardCharsets.UTF_8));
	}

	private JSONObject actionResponse(ServerIO io, boolean play) throws IOException, InterruptedException {
		try {
			byte[] body = io.read(play ? ActionParser.MAX_JSON_BYTES : CancelActionParser.MAX_JSON_BYTES);
			if (body == null || body.length == 0) return actionError(Code.INVALID_REQUEST);
			if (engine == null) return actionError(Code.ENGINE_UNAVAILABLE);
			if (play) {
				ActionDefinition definition = actionParser.parse(body);
				ActionEngine.Accepted accepted = enqueueMotion(() -> engine.submit(definition)).get();
				return actionResult("accepted", accepted.actionId);
			}
			UUID id = CancelActionParser.parse(body);
			boolean cancelled = enqueueMotion(() -> engine.cancel(id)).get();
			return actionResult(cancelled ? "cancelled" : "no_op", id);
		} catch (ServerIO.FrameException ex) {
			return actionError(ex.reason() == ServerIO.FrameError.LIMIT_EXCEEDED
					? Code.RESOURCE_LIMIT : Code.INVALID_REQUEST);
		} catch (ActionValidationException ex) {
			return actionError(ex.getCode() == ActionValidationException.Code.RESOURCE_LIMIT
					? Code.RESOURCE_LIMIT : Code.INVALID_REQUEST);
		} catch (AdmissionClosedException ex) {
			return actionError(Code.ENGINE_UNAVAILABLE);
		} catch (ExecutionException ex) {
			Throwable cause = ex.getCause();
			if (cause instanceof Error) throw (Error) cause;
			if (cause instanceof ActionEngine.EngineException) {
				return actionError(((ActionEngine.EngineException) cause).getCode());
			}
			report(ex);
			return actionError(Code.INTERNAL_ERROR);
		} catch (ActionEngine.EngineException ex) {
			return actionError(ex.getCode());
		} catch (RuntimeException ex) {
			report(ex);
			return actionError(Code.INTERNAL_ERROR);
		}
	}

	private static JSONObject actionResult(String status, UUID id) {
		return new JSONObject().put("Status", status).put("ActionId", id.toString());
	}

	private static JSONObject actionError(Code code) {
		String message;
		switch (code) {
		case INVALID_REQUEST: message = "Invalid action request frame, JSON, or value."; break;
		case RESOURCE_LIMIT: message = "Action request exceeds a size, time, or capacity limit."; break;
		case ENGINE_UNAVAILABLE: message = "Action engine is unavailable."; break;
		case INTERNAL_ERROR: message = "Internal action request failure."; break;
		default: throw new AssertionError(code);
		}
		return new JSONObject().put("Status", "error").put("Code", code.name()).put("Message", message);
	}

	private static IOException commandFailure(String command, Throwable cause) {
		String code = cause instanceof ActionEngine.EngineException
				? " (" + ((ActionEngine.EngineException) cause).getCode() + ")" : "";
		return new IOException("Legacy command " + command + " failed" + code, cause);
	}

	private static byte[] requiredBody(ServerIO io) throws IOException {
		byte[] bytes = io.read(Integer.MAX_VALUE);
		if (bytes == null) throw new IOException("Missing legacy command body frame");
		return bytes;
	}

	private LegacyMotionAdapter requireMotion() throws IOException {
		if (motion == null) throw new IOException("Motion runtime is unavailable");
		return motion;
	}

	/** Only already validated, nonblocking Engine enqueue operations enter here. */
	<T> Future<T> enqueueMotion(Supplier<Future<T>> enqueue) throws IOException {
		synchronized (gate) {
			checkAdmission();
			return enqueue.get();
		}
	}

	private void permitExternalIo() throws IOException {
		synchronized (gate) { checkAdmission(); }
	}

	private void checkAdmission() throws AdmissionClosedException {
		if (stopping) throw new AdmissionClosedException();
	}

	private static final class AdmissionClosedException extends IOException {
		private static final long serialVersionUID = 1L;

		AdmissionClosedException() { super("TCP admission is closed"); }
	}

	private void handleAudioStream(ServerIO io)
			throws IOException, InterruptedException {
		StreamingAudioPlayer.Connection acquired =
				audioStreamingPlayer.tryAcquireConnection();
		if (acquired == null) {
			sendError(io, ERROR_BUSY);
			return;
		}

		try (StreamingAudioPlayer.Connection connection = acquired) {
			sendStatus(io, STATUS_CONNECTION_READY);
			boolean streaming = false;
			while (true) {
				byte[] record;
				try {
					record = io.read(AUDIO_STREAM_MAX_RECORD_BYTES);
				} catch (ServerIO.FrameException exception) {
					throw new ProtocolFailure("Invalid audio stream frame.", exception);
				}
				if (record == null) {
					return;
				}
				if (record.length == 0) {
					throw new ProtocolFailure("Empty audio stream record.");
				}

				int type = record[0] & 0xff;
				if (type == RECORD_START) {
					requireLength(record, 1, "START");
					if (streaming) {
						throw new ProtocolFailure("START received while streaming.");
					}
					permitExternalIo();
					startAudio(connection);
					sendStatus(io, STATUS_STARTED);
					streaming = true;
				} else if (type == RECORD_DATA) {
					if (!streaming) {
						throw new ProtocolFailure("DATA received while idle.");
					}
					if (record.length < 3 || ((record.length - 1) & 1) != 0) {
						throw new ProtocolFailure("Invalid DATA PCM length.");
					}
					byte[] pcm = new byte[record.length - 1];
					System.arraycopy(record, 1, pcm, 0, pcm.length);
					StreamingAudioPlayer.OfferResult result =
							offerAudio(connection, pcm);
					if (result == StreamingAudioPlayer.OfferResult.FULL) {
						sendError(io, ERROR_QUEUE_OVERFLOW);
						streaming = false;
					}
				} else if (type == RECORD_END) {
					requireLength(record, 1, "END");
					if (!streaming) {
						throw new ProtocolFailure("END received while idle.");
					}
					endAudio(connection);
					sendStatus(io, STATUS_ENDED);
					streaming = false;
				} else if (type == RECORD_CANCEL) {
					requireLength(record, 1, "CANCEL");
					if (!streaming) {
						throw new ProtocolFailure("CANCEL received while idle.");
					}
					cancelAudio(connection);
					sendStatus(io, STATUS_CANCELLED);
					streaming = false;
				} else {
					throw new ProtocolFailure("Unknown audio stream record type.");
				}
			}
		} catch (ProtocolFailure exception) {
			sendErrorPreserving(io, ERROR_PROTOCOL, exception);
			throw exception;
		} catch (AudioFailure exception) {
			sendErrorPreserving(io, ERROR_AUDIO, exception);
			throw exception;
		}
	}

	private static void requireLength(byte[] record, int expected, String name)
			throws ProtocolFailure {
		if (record.length != expected) {
			throw new ProtocolFailure(name + " record has invalid length.");
		}
	}

	private static void startAudio(StreamingAudioPlayer.Connection connection)
			throws AudioFailure, InterruptedException {
		try {
			connection.start();
		} catch (IOException exception) {
			throw new AudioFailure("Unable to start streaming audio.", exception);
		}
	}

	private static StreamingAudioPlayer.OfferResult offerAudio(
			StreamingAudioPlayer.Connection connection, byte[] pcm)
			throws AudioFailure, InterruptedException {
		try {
			return connection.offerPcm(pcm);
		} catch (IOException exception) {
			throw new AudioFailure("Unable to queue streaming audio.", exception);
		}
	}

	private static void endAudio(StreamingAudioPlayer.Connection connection)
			throws AudioFailure, InterruptedException {
		try {
			connection.end();
		} catch (IOException exception) {
			throw new AudioFailure("Unable to end streaming audio.", exception);
		}
	}

	private static void cancelAudio(StreamingAudioPlayer.Connection connection)
			throws AudioFailure, InterruptedException {
		try {
			connection.cancel();
		} catch (IOException exception) {
			throw new AudioFailure("Unable to cancel streaming audio.", exception);
		}
	}

	private static void sendStatus(ServerIO io, int code) throws IOException {
		sendResponse(io, RESPONSE_STATUS, code);
	}

	private static void sendError(ServerIO io, int code) throws IOException {
		sendResponse(io, RESPONSE_ERROR, code);
	}

	private static void sendResponse(ServerIO io, int type, int code)
			throws IOException {
		io.write(new byte[] { (byte) type, (byte) code });
	}

	private static void sendErrorPreserving(
			ServerIO io, int code, IOException primary) {
		try {
			sendError(io, code);
		} catch (IOException responseFailure) {
			primary.addSuppressed(responseFailure);
		}
	}

	private static final class ProtocolFailure extends IOException {
		private static final long serialVersionUID = 1L;

		private ProtocolFailure(String message) {
			super(message);
		}

		private ProtocolFailure(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private static final class AudioFailure extends IOException {
		private static final long serialVersionUID = 1L;

		private AudioFailure(String message, Throwable cause) {
			super(message, cause);
		}
	}
}

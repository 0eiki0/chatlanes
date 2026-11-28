package de.chatlanes;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import de.chatlanes.mixin.ChatComponentAccessor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.client.multiplayer.chat.GuiMessageSource;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.RegistryOps;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Speichert die Nachrichten aller Tabs pro Server in config/chatlanes/history/<server>.jsonl
 * und stellt sie beim nächsten Betreten des Servers wieder her (sie landen dabei wieder in den richtigen Tabs).
 */
public final class ChatHistory {
	private static final Logger LOGGER = LoggerFactory.getLogger("chatlanes");
	private static final ChatHistory INSTANCE = new ChatHistory();

	/** Schreiben passiert im Hintergrund, damit das Spiel nicht ruckelt. */
	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "ChatLanes-History");
		thread.setDaemon(true);
		return thread;
	});

	private @Nullable Path file;
	private @Nullable RegistryOps<JsonElement> ops;
	private boolean restoring;
	/** Zeitstempel der gerade wiederhergestellten Nachricht. */
	private long restoreTime;
	private boolean restoredThisSession;
	/**
	 * Netzwerkverbindung, für die der Verlauf schon geladen wurde. Ein Proxy (Velocity/BungeeCord) behält beim
	 * Serverwechsel dieselbe Verbindung, Minecraft baut aber eine neue Spielsitzung auf (JOIN feuert erneut).
	 */
	private java.lang.ref.WeakReference<net.minecraft.network.Connection> restoredConnection = new java.lang.ref.WeakReference<>(null);
	/** Anzahl Zeilen in der aktuellen Datei – wird nur im Hintergrund-Thread {@link #io} benutzt. */
	private int linesInFile;

	private ChatHistory() {
	}

	public static ChatHistory get() {
		return INSTANCE;
	}

	public static Path directory() {
		return FabricLoader.getInstance().getConfigDir().resolve("chatlanes").resolve("history");
	}

	public boolean isRestoring() {
		return this.restoring;
	}

	public long restoreTime() {
		return this.restoreTime;
	}

	private @Nullable Path closedFile() {
		return this.file == null ? null : this.file.resolveSibling(this.file.getFileName().toString().replace(".jsonl", ".closed.json"));
	}

	/** Mit × geschlossene Msg-Tabs pro Server merken, damit sie nach einem Neustart geschlossen bleiben. */
	void saveClosedTabs(java.util.Map<String, Long> closed) {
		Path path = this.closedFile();
		if (path == null) {
			return;
		}
		JsonObject json = new JsonObject();
		closed.forEach(json::addProperty);
		String text = json.toString();
		this.io.submit(() -> {
			try {
				de.chatlanes.config.SafeFiles.writeString(path, text);
			} catch (IOException e) {
				LOGGER.warn("Konnte geschlossene Msg-Tabs nicht speichern: {}", e.getMessage());
			}
		});
	}

	private java.util.Map<String, Long> loadClosedTabs() {
		Path path = this.closedFile();
		java.util.Map<String, Long> closed = new java.util.HashMap<>();
		if (path != null && Files.exists(path)) {
			try {
				JsonObject json = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
				json.entrySet().forEach(e -> closed.put(e.getKey(), e.getValue().getAsLong()));
			} catch (IOException | RuntimeException e) {
				LOGGER.warn("Konnte geschlossene Msg-Tabs nicht lesen: {}", e.getMessage());
			}
		}
		return closed;
	}

	/** Dateiname aus Serveradresse bzw. Weltname, z. B. "server_example.org.jsonl". */
	public static String serverKey(Minecraft minecraft) {
		ServerData server = minecraft.getCurrentServer();
		String key;
		if (server != null && server.ip != null && !server.ip.isBlank()) {
			key = "server_" + server.ip;
		} else if (minecraft.getSingleplayerServer() != null) {
			key = "world_" + minecraft.getSingleplayerServer().getWorldData().getLevelName();
		} else {
			key = "unknown";
		}
		return key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
	}

	public void onJoin(ClientPacketListener connection, Minecraft minecraft) {
		this.ops = connection.registryAccess().createSerializationContext(JsonOps.INSTANCE);
		this.file = directory().resolve(serverKey(minecraft) + ".jsonl");
		ChatLanes.get().setClosedPrivateTabs(this.loadClosedTabs());
		if (!ChatLanes.get().config().saveHistory || !ChatLanes.get().isEnabled()) {
			return;
		}

		net.minecraft.network.Connection network = connection.getConnection();
		if (this.restoredThisSession || this.restoredConnection.get() == network) {
			// z. B. Server-Transfer oder Serverwechsel hinter einem Proxy: nur beim echten Betreten laden.
			return;
		}
		this.restoredThisSession = true;
		this.restoredConnection = new java.lang.ref.WeakReference<>(network);
		// Noch ausstehende Schreibvorgänge (z. B. vom letzten Besuch) abwarten, damit nichts fehlt.
		this.awaitIo();
		// Direkt lesen (die Datei ist auf maxHistory Zeilen begrenzt), damit der alte Verlauf VOR den neuen Nachrichten steht.
		Path path = this.file;
		int limit = ChatLanes.get().config().maxHistory;
		List<String> lines = readLastLines(path, limit);
		// Kürzen passiert im Hintergrund-Thread – dort laufen auch alle anderen Schreibzugriffe.
		this.io.submit(() -> this.linesInFile = trimToLimit(path, limit));
		if (!lines.isEmpty()) {
			this.restore(minecraft, path, lines);
		}
	}

	/** Chat wurde beim Trennen geleert → beim nächsten Betreten wieder herstellen. */
	public void onChatCleared() {
		this.restoredThisSession = false;
	}

	public void onDisconnect() {
		this.file = null;
		this.ops = null;
	}

	/** Wartet kurz, bis der Hintergrund-Thread alles Ausstehende geschrieben hat. */
	private void awaitIo() {
		try {
			this.io.submit(() -> {
			}).get(2, java.util.concurrent.TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
			LOGGER.debug("Warten auf den Chatverlauf-Thread abgebrochen", e);
		}
	}

	private static List<String> readLastLines(Path path, int limit) {
		if (!Files.exists(path)) {
			return List.of();
		}
		try {
			List<String> all = Files.readAllLines(path, StandardCharsets.UTF_8);
			return new ArrayList<>(all.subList(Math.max(0, all.size() - limit), all.size()));
		} catch (IOException | UncheckedIOException e) {
			LOGGER.warn("Konnte gespeicherten Chatverlauf {} nicht lesen", path, e);
			return List.of();
		}
	}

	/** Datei auf die letzten limit Zeilen kürzen (nur im Hintergrund-Thread aufrufen). @return Zeilen danach */
	private static int trimToLimit(Path path, int limit) {
		if (!Files.exists(path)) {
			return 0;
		}
		try {
			List<String> all = Files.readAllLines(path, StandardCharsets.UTF_8);
			if (all.size() <= limit) {
				return all.size();
			}
			List<String> last = all.subList(all.size() - limit, all.size());
			de.chatlanes.config.SafeFiles.writeString(path, String.join("\n", last) + "\n");
			return last.size();
		} catch (IOException | UncheckedIOException e) {
			LOGGER.warn("Konnte gespeicherten Chatverlauf {} nicht kürzen", path, e);
			return 0;
		}
	}

	private void restore(Minecraft minecraft, Path path, List<String> lines) {
		if (this.ops == null || !path.equals(this.file)) {
			return;
		}
		ChatComponentAccessor chat = (ChatComponentAccessor) minecraft.gui.hud.getChat();
		long lastTime = 0L;
		this.restoring = true;
		try {
			for (String line : lines) {
				try {
					JsonObject json = JsonParser.parseString(line).getAsJsonObject();
					Component message = ComponentSerialization.CODEC.parse(this.ops, json.get("c")).getOrThrow();
					lastTime = json.has("t") ? json.get("t").getAsLong() : lastTime;
					this.restoreTime = lastTime;
					ChatLanes.get().setRestoreCapturedTab(json.has("x") ? json.get("x").getAsString() : null);
					chat.chatlanes$addMessage(message, null, GuiMessageSource.SYSTEM_CLIENT, null);
				} catch (RuntimeException e) {
					LOGGER.debug("Überspringe beschädigte Zeile im Chatverlauf", e);
				}
			}

			String when = lastTime > 0 ? new SimpleDateFormat("dd.MM.yyyy HH:mm").format(new Date(lastTime)) : "?";
			Component separator = Component.translatable("chatlanes.history.separator", when).withStyle(ChatFormatting.GRAY);
			ChatLanes.get().markEverywhere(separator);
			chat.chatlanes$addMessage(separator, null, GuiMessageSource.SYSTEM_CLIENT, null);
		} finally {
			ChatLanes.get().setRestoreCapturedTab(null);
			this.restoring = false;
		}
	}

	/** Neue Nachricht empfangen → im Hintergrund anhängen. */
	void onMessage(GuiMessage message, @Nullable String capturedTab) {
		Path path = this.file;
		RegistryOps<JsonElement> registryOps = this.ops;
		if (path == null || registryOps == null || this.restoring || !ChatLanes.get().config().saveHistory) {
			return;
		}

		JsonElement content;
		try {
			content = ComponentSerialization.CODEC.encodeStart(registryOps, message.content()).getOrThrow();
		} catch (RuntimeException e) {
			LOGGER.debug("Nachricht konnte nicht gespeichert werden", e);
			return;
		}
		JsonObject json = new JsonObject();
		json.addProperty("t", System.currentTimeMillis());
		if (capturedTab != null) {
			json.addProperty("x", capturedTab); // per Befehl-Ausgabe einem Kanal zugeordnet
		}
		json.add("c", content);
		String line = json.toString() + "\n";
		int limit = ChatLanes.get().config().maxHistory;

		this.io.submit(() -> {
			try {
				Files.createDirectories(path.getParent());
				Files.writeString(path, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
				// Gelegentlich auf das Limit kürzen.
				if (++this.linesInFile > limit * 2) {
					this.linesInFile = trimToLimit(path, limit);
				}
			} catch (IOException e) {
				LOGGER.warn("Konnte Chatverlauf nicht speichern: {}", e.getMessage());
			}
		});
	}

	/** Löscht alle gespeicherten Verläufe. @return Anzahl gelöschter Dateien */
	public int deleteAll() {
		// Im Hintergrund-Thread löschen, damit kein gerade laufender Schreibvorgang die Datei wieder anlegt.
		try {
			return this.io.submit(this::deleteAllNow).get(5, java.util.concurrent.TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return 0;
		} catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
			LOGGER.warn("Konnte gespeicherte Chatverläufe nicht löschen", e);
			return 0;
		}
	}

	private int deleteAllNow() {
		Path dir = directory();
		this.linesInFile = 0;
		if (!Files.isDirectory(dir)) {
			return 0;
		}
		int deleted = 0;
		try (Stream<Path> files = Files.list(dir)) {
			for (Path path : files.filter(p -> p.getFileName().toString().endsWith(".jsonl") || p.getFileName().toString().endsWith(".closed.json")).toList()) {
				Files.deleteIfExists(path);
				if (path.getFileName().toString().endsWith(".jsonl")) {
					deleted++;
				}
			}
		} catch (IOException e) {
			LOGGER.warn("Konnte gespeicherte Chatverläufe nicht löschen", e);
		}
		return deleted;
	}

	/** Anzahl gespeicherter Server/Welten – für die Anzeige im Menü. */
	public static int savedFileCount() {
		Path dir = directory();
		if (!Files.isDirectory(dir)) {
			return 0;
		}
		try (Stream<Path> files = Files.list(dir)) {
			return (int) files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).count();
		} catch (IOException e) {
			return 0;
		}
	}
}

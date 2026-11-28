package de.chatlanes.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Schreibt Dateien sicher: erst in eine Hilfsdatei daneben, dann in einem Schritt umbenennen.
 * Stürzt das Spiel mitten im Schreiben ab, bleibt die alte Datei unbeschädigt.
 */
public final class SafeFiles {
	private SafeFiles() {
	}

	public static void writeString(Path path, String text) throws IOException {
		Path parent = path.toAbsolutePath().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path temp = path.resolveSibling(path.getFileName() + ".tmp");
		Files.writeString(temp, text, StandardCharsets.UTF_8);
		try {
			Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
		}
	}
}

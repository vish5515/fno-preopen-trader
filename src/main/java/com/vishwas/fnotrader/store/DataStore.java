package com.vishwas.fnotrader.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vishwas.fnotrader.config.NseProperties;

/** Stores every captured dataset as JSON/CSV files under {data-dir}/{yyyy-MM-dd}/ . */
@Component
public class DataStore {

    private final Path root;
    private final ObjectMapper mapper;

    public DataStore(NseProperties props, ObjectMapper mapper) {
        this.root = Path.of(props.dataDir()).toAbsolutePath().normalize();
        this.mapper = mapper;
    }

    public Path dayDir(LocalDate date) {
        return root.resolve(date.toString());
    }

    public Path file(LocalDate date, String relative) {
        return dayDir(date).resolve(relative);
    }

    public boolean exists(LocalDate date, String relative) {
        return Files.isRegularFile(file(date, relative));
    }

    public void writeJson(LocalDate date, String relative, Object value) {
        try {
            writeAtomically(file(date, relative), mapper.writeValueAsBytes(value));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void writeText(LocalDate date, String relative, String text) {
        try {
            writeAtomically(file(date, relative), text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public <T> Optional<T> readJson(LocalDate date, String relative, Class<T> type) {
        Path p = file(date, relative);
        if (!Files.isRegularFile(p)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(p.toFile(), type));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Optional<String> readText(LocalDate date, String relative) {
        Path p = file(date, relative);
        try {
            return Files.isRegularFile(p) ? Optional.of(Files.readString(p, StandardCharsets.UTF_8)) : Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Dates that have a stored folder, newest first. */
    public List<LocalDate> dates() {
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }
        List<LocalDate> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(root)) {
            s.filter(Files::isDirectory).forEach(p -> {
                try {
                    out.add(LocalDate.parse(p.getFileName().toString()));
                } catch (DateTimeParseException ignored) {
                    // not a day folder
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        out.sort(Collections.reverseOrder());
        return out;
    }

    /** Symbols that have a stored intraday series for the day. */
    public List<String> intradaySymbols(LocalDate date) {
        Path dir = file(date, "intraday");
        if (!Files.isDirectory(dir)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.forEach(p -> {
                String n = p.getFileName().toString();
                if (n.endsWith(".json")) {
                    out.add(SymbolFiles.decode(n.substring(0, n.length() - 5)));
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Collections.sort(out);
        return out;
    }

    private void writeAtomically(Path target, byte[] data) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }
}

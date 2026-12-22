package app.filesplus.extension.ops;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Append-only operation journal. All access is serialized by the file executor. */
public final class Journal {
    private static final long MAX_BYTES = 10L * 1024 * 1024;
    public static final String SOURCE_TRASH_FAILED = "SOURCE_TRASH_FAILED";
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    public enum Phase {
        PLANNED, COPIED, VERIFIED, RESERVING, RESERVED, COMMITTED, SOURCE_TRASHED,
        RENAMED, DONE, FAILED, ROLLED_BACK;

        public boolean terminal() { return this == DONE || this == FAILED || this == ROLLED_BACK; }
    }

    public enum PathKind { RENAME, COPY, COPY_MOVE }

    /** A failed append can leave a torn or a durable record. Stop the live item and reload before recovery. */
    public static final class WriteFailure extends RuntimeException {
        WriteFailure(IOException cause) { super(cause); }
    }

    public static final class Source {
        final String path;
        final String volume;
        final boolean removable;
        final PathKind kind;
        final Map<String, Fs.Stat> tree;
        final String refused;

        public Source(String path, String volume, boolean removable, PathKind kind,
                      Fs fs, Fs.Stat stat, int treeLimit) throws IOException {
            this(path, volume, removable, kind, pickTree(fs, path, kind, stat, treeLimit), null);
        }

        public Source(String path, String volume, boolean removable, PathKind kind, Fs.Stat stat, String refused) {
            this(path, volume, removable, kind, stat == null ? Collections.emptyMap()
                    : Collections.singletonMap("", stat), refused);
        }

        private Source(String path, String volume, boolean removable, PathKind kind,
                       Map<String, Fs.Stat> tree, String refused) {
            this.path = path;
            this.volume = volume;
            this.removable = removable;
            this.kind = kind;
            this.tree = tree;
            this.refused = refused;
        }

        private static Map<String, Fs.Stat> pickTree(Fs fs, String path, PathKind kind, Fs.Stat stat, int limit)
                throws IOException {
            if (stat == null) throw new Fs.SourceChanged(path);
            return JournalTree.snapshot(fs, path, limit, kind != PathKind.RENAME, stat);
        }
    }

    public final class Job {
        public final String id;
        public final String owner;
        public final String mode;
        public final String destination;
        public final String volume;
        public final boolean removable;
        public final long started;
        public final List<Item> items;
        public final String dayFile;
        final Fs.Stat parent;
        public long ended;

        Job(String dayFile, String id, String owner, String mode, String destination, String volume, boolean removable,
            long started, Fs.Stat parent, List<Source> sources) {
            this.dayFile = dayFile;
            this.id = id;
            this.owner = owner;
            this.mode = mode;
            this.destination = destination;
            this.volume = volume;
            this.removable = removable;
            this.started = started;
            this.parent = parent;
            List<Item> all = new ArrayList<>();
            for (Source source : sources) all.add(new Item(this, all.size(), source));
            items = Collections.unmodifiableList(all);
        }

        public Item item(String path) {
            for (Item item : items) if (item.source.equals(path)) return item;
            throw new IllegalArgumentException("Path outside the paste: " + path);
        }

        public boolean finished() {
            for (Item item : items) if (!item.phase.terminal()) return false;
            return true;
        }

        void finish() {
            if (ended != 0 || !finished()) return;
            long at = clock.getAsLong();
            append(dayFile, fields("kind", "DONE", "opId", id, "at", at));
            ended = at;
        }

        public void close() {
            active.remove(id);
            finish();
            try {
                retainIfNeeded();
            } catch (IOException e) {
                throw new WriteFailure(e);
            }
        }
    }

    public final class Item {
        public final Job job;
        public final int number;
        public final String source;
        public final String sourceVolume;
        public final boolean sourceRemovable;
        public final boolean folder;
        public final String name;
        public final String tempName;
        public final String trashId;
        public final String refused;
        /** The per-file manifest; null until loaded when the journal keeps it in a sidecar. */
        private Map<String, Fs.Stat> tree;
        private Map<String, Object> treeRef;
        private Fs.Stat root;
        private long fileCount;
        private long byteCount;
        /** The per-file digests; null until loaded when the journal keeps them in a sidecar. */
        private Map<String, String> hashes = Collections.emptyMap();
        private Map<String, Object> hashesRef;
        /** Time of the last recovery record for this item, 0 if none. */
        public long recoveryAt;
        public PathKind pathKind;
        public Phase phase = Phase.PLANNED;
        public String targetName;
        public String reason;
        public String recovery;
        public int attempts;
        long reservedAt;
        Fs.Stat reservation;
        Fs.Stat tempIdentity;
        Fs.Stat verifiedIdentity;
        long trashAt;
        Fs.Stat trashReservation;

        Item(Job job, int number, Source source) {
            this.job = job;
            this.number = number;
            this.source = source.path;
            this.sourceVolume = source.volume;
            this.sourceRemovable = source.removable;
            this.pathKind = source.kind;
            this.refused = source.refused;
            setTree(new LinkedHashMap<>(source.tree));
            this.folder = root != null && root.type == Fs.Type.DIRECTORY;
            this.name = new File(source.path).getName();
            tempName = VerifiedCopy.partName(job.id, number);
            trashId = job.id + "-" + number;
        }

        private void setTree(Map<String, Fs.Stat> manifest) {
            tree = manifest;
            treeRef = null;
            root = manifest.get("");
            fileCount = 0;
            byteCount = 0;
            for (Fs.Stat stat : manifest.values()) {
                if (stat.type != Fs.Type.FILE) continue;
                fileCount++;
                byteCount += stat.size;
            }
        }

        public long bytes() { return byteCount; }

        public long files() { return fileCount; }

        public List<String> relativePaths() throws IOException { return new ArrayList<>(tree().keySet()); }

        /** The per-file manifest, read from its sidecar on first use. */
        Map<String, Fs.Stat> tree() throws IOException {
            if (tree == null) {
                Map<String, Fs.Stat> loaded = new LinkedHashMap<>();
                readSidecar(this, treeRef, "M").forEach((key, value) -> loaded.put(key, readStat(value)));
                if (!loaded.containsKey("") || !JournalTree.matches(root, loaded.get(""), true)) {
                    throw new IOException("Journal sidecar does not match its plan: " + trashId);
                }
                tree = loaded;
            }
            return tree;
        }

        /** The per-file digests, read from their sidecar on first use. */
        Map<String, String> hashes() throws IOException {
            if (hashes == null) {
                Map<String, String> loaded = new LinkedHashMap<>();
                readSidecar(this, hashesRef, "H").forEach((key, value) -> loaded.put(key, (String) value));
                hashes = loaded;
            }
            return hashes;
        }

        public VerifiedCopy.Observer observer(BiConsumer<String, Throwable> logger) {
            return new VerifiedCopy.Observer() {
                @Override public String opId() { return job.id; }
                @Override public int partNumber(int attempt) { return number; }
                @Override public void partStarted(String path) throws IOException { staging(path); }
                @Override public void partFinished(String path) {}
                @Override public void partCreated(Fs.Stat identity) { temporaryCreated(identity); }
                @Override public void copied(Map<String, String> hashes) { Item.this.copied(hashes); }
                @Override public void verified() throws IOException {
                    checkSource();
                    Item.this.verified();
                }
                @Override public void reserved(String path) { reserving(path); }
                @Override public void reservationCreated(Fs.Stat identity) { Item.this.reserved(identity); }
                @Override public void reservationSettled(String path) throws IOException { abandonReservation(); }
                @Override public void reservationDone(String path) {}
                @Override public void published(String path) { committed(); }
                @Override public void log(String message, Throwable error) { logger.accept(message, error); }
            };
        }

        public String temporary() { return fs.child(job.destination, tempName); }
        public String target() { return targetName == null ? null : fs.child(job.destination, targetName); }

        public void checkDestination() throws IOException {
            if (target() == null || !JournalTree.sameContent(fs, target(), tree(), hashes())) {
                throw new Fs.SourceChanged(target());
            }
        }

        /**
         * The check right before the source of a finished copy goes to the trash. On a server the copy was already
         * read back in full, so only identity, structure and sizes are compared again, not every byte.
         */
        public void checkCommitted() throws IOException {
            if (!fs.exclusiveRename(job.destination)) {
                checkDestination();
                return;
            }
            Fs.Stat now = target() == null ? null : fs.lstat(target());
            if (verifiedIdentity == null || !verifiedIdentity.sameFile(now)
                    || !JournalTree.sameShape(fs, target(), tree(), now)) throw new Fs.SourceChanged(target());
        }

        public void checkSource() throws IOException {
            if (!JournalTree.sameSource(fs, source, tree(), true, pathKind != PathKind.RENAME)) {
                throw new Fs.SourceChanged(source);
            }
        }

        public void staging(String path) throws IOException {
            if (!temporary().equals(path) || (phase != Phase.PLANNED && phase != Phase.COPIED
                    && phase != Phase.VERIFIED)) throw new IOException("Cannot stage " + path + " in " + phase);
            if (phase != Phase.PLANNED || tempIdentity != null) {
                writeState(Phase.PLANNED, "tempIdentity", null, "verifiedIdentity", null, "hashes", Collections.emptyMap());
            }
        }

        public void copied(Map<String, String> digests) {
            if (!folder) {
                writeState(Phase.COPIED, "hashes", digests);
                return;
            }
            Map<String, Object> ref = writeSidecar(this, "H", new LinkedHashMap<>(digests));
            writeState(Phase.COPIED, "hashesRef", ref);
            hashes = new LinkedHashMap<>(digests);
        }
        public void verified() throws IOException {
            Fs.Stat identity = fs.lstat(temporary());
            if (tempIdentity == null || !tempIdentity.sameFile(identity)) throw new Fs.SourceChanged(temporary());
            writeState(Phase.VERIFIED, "verifiedIdentity", stat(identity));
        }
        public void temporaryCreated(Fs.Stat identity) { writeState(phase, "tempIdentity", stat(identity)); }

        public void reserving(String candidate) {
            writeState(Phase.RESERVING, "name", new File(candidate).getName(), "reservation", null);
        }

        public void reserved(Fs.Stat identity) { writeState(Phase.RESERVED, "reservation", stat(identity)); }

        public void abandonReservation() throws IOException {
            if (phase != Phase.RESERVING && phase != Phase.RESERVED) return;
            // A failed cleanup must leave enough information for recovery to remove the placeholder.
            if (reservation != null && reservation.sameFile(fs.lstat(target())) &&
                    Recovery.empty(fs, target(), reservation, folder)) {
                throw new IOException("Cannot clear reservation: " + target());
            }
            if (reservation != null && pathKind != PathKind.RENAME && fs.lstat(temporary()) == null
                    && fs.lstat(target()) != null) throw new IOException("Publication outcome uncertain: " + target());
            writeState(pathKind == PathKind.RENAME ? Phase.PLANNED : Phase.VERIFIED,
                    "name", null, "reservation", null);
        }

        void trashReserving() { writeState(phase, "trashAt", clock.getAsLong(), "trashReservation", null); }

        void trashReserved(Fs.Stat identity) { writeState(phase, "trashReservation", stat(identity)); }

        public void copyFallback(Fs.Stat sourceStat, int limit) throws IOException {
            if (!JournalTree.matches(root, sourceStat, true)) throw new Fs.SourceChanged(source);
            Map<String, Fs.Stat> manifest = new LinkedHashMap<>(JournalTree.snapshot(fs, source, limit, true, sourceStat));
            Map<String, Object> snapshot = new LinkedHashMap<>();
            manifest.forEach((key, value) -> snapshot.put(key, stat(value)));
            if (!folder) {
                writeState(Phase.PLANNED, "pathKind", PathKind.COPY_MOVE.name(), "manifest", snapshot);
                return;
            }
            Map<String, Object> ref = writeSidecar(this, "M", snapshot);
            long files = 0;
            long bytes = 0;
            for (Fs.Stat stat : manifest.values()) {
                if (stat.type != Fs.Type.FILE) continue;
                files++;
                bytes += stat.size;
            }
            writeState(Phase.PLANNED, "pathKind", PathKind.COPY_MOVE.name(), "manifestRef", ref,
                    "root", stat(manifest.get("")), "files", files, "bytes", bytes);
            setTree(manifest);
        }

        public void committed() { writeState(Phase.COMMITTED); }
        public void renamed() { writeState(Phase.RENAMED); }
        public void sourceTrashed() { writeState(Phase.SOURCE_TRASHED); }
        public void done() { writeState(Phase.DONE); }
        public void fail(String detail) { writeState(Phase.FAILED, "reason", detail); }

        /**
         * The destination is committed but the source could not go to the trash and is still in place. Ends the
         * item for good, so no later recovery moves a source the user was told was kept.
         */
        public void keepSource() {
            if (phase != Phase.COMMITTED) throw new IllegalStateException("Source kept in " + phase);
            // Nothing looks at a failed item again, so a passing error must not leave an empty entry in the trash.
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    JournalTrash.clearReservation(fs, this);
                    JournalTrash.clearTemporaryManifest(fs, this);
                    break;
                } catch (IOException e) {
                    warning.accept("Cannot clear the trash placeholder of " + source + ": " + e);
                }
            }
            fail(SOURCE_TRASH_FAILED);
        }
        void rolledBack() { writeState(Phase.ROLLED_BACK); }

        public void noteFailure(String detail) {
            if (!phase.terminal()) writeState(phase, "reason", detail);
        }

        public void failIfClean(String detail) {
            if (phase.terminal()) return;
            if (phase == Phase.COMMITTED || phase == Phase.RENAMED || phase == Phase.SOURCE_TRASHED
                    || phase == Phase.RESERVED || phase == Phase.RESERVING) {
                writeState(phase, "reason", detail);
                return;
            }
            try {
                if (fs.lstat(temporary()) != null) {
                    writeState(phase, "reason", detail);
                    return;
                }
            } catch (IOException e) {
                writeState(phase, "reason", detail);
                return;
            }
            fail(detail);
        }

        void result(String result, String detail) {
            if (result.equals(recovery) && java.util.Objects.equals(detail, reason)) return;
            record("RECOVERY_RESULT", fields("result", result, "reason", detail));
        }

        void failedAttempt(String detail, boolean manual) {
            int next = manual && attempts >= 3 ? 3 : attempts + 1;
            record("RECOVERY_ATTEMPT", fields("attempts", next, "reason", detail));
        }

        private void writeState(Phase next, Object... extras) {
            Map<String, Object> change = fields(extras);
            change.put("state", next.name());
            record("STATE", change);
        }

        private void record(String kind, Map<String, Object> change) {
            change.put("kind", kind);
            change.put("opId", job.id);
            change.put("item", number);
            change.put("at", clock.getAsLong());
            append(job.dayFile, change);
            apply(change);
        }

        void apply(Map<String, Object> change) {
            String kind = string(change, "kind");
            if ("STATE".equals(kind)) {
                Phase next = Phase.valueOf(string(change, "state"));
                String newName = string(change, "name");
                if (newName != null && !safeName(newName)) throw new IllegalArgumentException("Invalid journal name");
                Map<String, String> newHashes = change.containsKey("hashes") ? readHashes(change.get("hashes")) : null;
                Map<String, Object> newHashesRef = change.containsKey("hashesRef") ? sidecarRef(change.get("hashesRef")) : null;
                Fs.Stat newReservation = change.containsKey("reservation") ? readStat(change.get("reservation")) : null;
                Fs.Stat newTemp = change.containsKey("tempIdentity") ? readStat(change.get("tempIdentity")) : null;
                Map<String, Fs.Stat> newTree = change.containsKey("manifest") ? readTree(change.get("manifest")) : null;
                Map<String, Object> newTreeRef = change.containsKey("manifestRef") ? sidecarRef(change.get("manifestRef")) : null;
                Fs.Stat newRoot = newTreeRef != null ? readStat(change.get("root")) : null;
                if (newTreeRef != null && newRoot == null) throw new IllegalArgumentException("Sidecar without root");
                PathKind newPathKind = change.containsKey("pathKind") ? PathKind.valueOf(string(change, "pathKind")) : null;
                Fs.Stat newTrash = change.containsKey("trashReservation") ? readStat(change.get("trashReservation")) : null;
                Fs.Stat newVerified = change.containsKey("verifiedIdentity") ? readStat(change.get("verifiedIdentity")) : null;
                phase = next;
                if (newTree != null) setTree(newTree);
                if (newTreeRef != null) {
                    tree = null;
                    treeRef = newTreeRef;
                    root = newRoot;
                    fileCount = number(change, "files");
                    byteCount = number(change, "bytes");
                }
                if (newHashesRef != null) {
                    hashes = null;
                    hashesRef = newHashesRef;
                }
                if (newPathKind != null) pathKind = newPathKind;
                if (change.containsKey("trashAt")) trashAt = number(change, "trashAt");
                if (change.containsKey("trashReservation")) trashReservation = newTrash;
                if (change.containsKey("name")) targetName = newName;
                if (newHashes != null) {
                    hashes = newHashes;
                    hashesRef = null;
                }
                if (change.containsKey("reservation")) reservation = newReservation;
                if (change.containsKey("tempIdentity")) tempIdentity = newTemp;
                if (change.containsKey("verifiedIdentity")) verifiedIdentity = newVerified;
                if (phase == Phase.RESERVING && newName != null) reservedAt = number(change, "at");
                if (change.containsKey("reason")) reason = string(change, "reason");
                if (phase == Phase.DONE || phase == Phase.ROLLED_BACK) reason = null;
            } else if ("RECOVERY_ATTEMPT".equals(kind)) {
                attempts = Math.toIntExact(number(change, "attempts"));
                recovery = attempts >= 3 ? "NEEDS_ATTENTION" : "RETRY";
                reason = string(change, "reason");
                recoveryAt = number(change, "at");
            } else if ("RECOVERY_RESULT".equals(kind)) {
                recovery = string(change, "result");
                reason = string(change, "reason");
                recoveryAt = number(change, "at");
            }
        }
    }

    private final Fs fs;
    private final String directory;
    private final String owner;
    private final LongSupplier clock;
    private final Set<String> active = new HashSet<>();
    private volatile Consumer<String> warning = message -> {};

    public Journal(Fs fs, String directory, String owner, LongSupplier clock) {
        this.fs = fs;
        this.directory = directory;
        this.owner = owner;
        this.clock = clock;
    }

    /** Receives notes about journal entries that are skipped instead of stopping recovery. */
    public void setWarning(Consumer<String> warning) { this.warning = warning == null ? message -> {} : warning; }

    public Job begin(String mode, String destination, String volume, boolean removable, Fs.Stat parent,
                     List<Source> sources) throws IOException {
        if (fs.lstat(directory) == null) {
            try {
                fs.mkdir(directory);
            } catch (FileAlreadyExistsException ignored) {
                // An earlier process may have just created the private journal directory.
            }
        }
        long now = clock.getAsLong();
        String file = fs.child(directory, day(now).format(DAY) + ".jsonl");
        Job job = new Job(file, VerifiedCopy.newOpId(), owner, mode, destination, volume, removable, now, parent, sources);
        List<Object> items = new ArrayList<>();
        for (Item item : job.items) {
            // On a server that would cost a round trip per item; the exclusive create finds a clash as well.
            if (!fs.exclusiveRename(destination) && fs.lstat(item.temporary()) != null) throw new IOException("Temporary name already in use");
            Map<String, Object> entries = new LinkedHashMap<>();
            item.tree.forEach((key, value) -> entries.put(key, stat(value)));
            Map<String, Object> planned = fields("source", item.source, "volume", item.sourceVolume,
                    "removable", item.sourceRemovable, "pathKind", item.pathKind.name());
            if (item.folder) {
                // Keep the PLAN line small: the per-file manifest goes to a sidecar written (and synced) first.
                planned.put("manifest", fields("", stat(item.root)));
                planned.put("manifestRef", writeSidecar(item, "M", entries));
                planned.put("files", item.fileCount);
                planned.put("bytes", item.byteCount);
            } else {
                planned.put("manifest", entries);
            }
            planned.put("refused", item.refused);
            planned.put("temp", item.tempName);
            planned.put("trashId", item.trashId);
            items.add(planned);
        }
        append(file, fields("kind", "PLAN", "opId", job.id, "owner", owner, "at", now, "mode", mode,
                "destination", destination, "volume", volume, "removable", removable, "parent", stat(parent),
                "collision", "KEEP_BOTH", "items", items));
        active.add(job.id);
        return job;
    }

    boolean active(Job job) { return owner.equals(job.owner) && active.contains(job.id); }

    public List<Job> read() throws IOException {
        List<Job> jobs = new ArrayList<>();
        for (String file : dayFiles()) jobs.addAll(readFile(fs.child(directory, file)));
        Collections.reverse(jobs);
        jobs.sort(Comparator.comparingLong((Job job) -> job.started).reversed());
        return jobs;
    }

    private void retainIfNeeded() throws IOException {
        long total = 0;
        LocalDate oldest = day(clock.getAsLong()).minusDays(30);
        for (String file : dayFiles()) {
            Fs.Stat stat = fs.lstat(fs.child(directory, file));
            if (stat == null) continue;
            total += stat.size;
            if (total > MAX_BYTES || LocalDate.parse(file.substring(0, 8), DAY).isBefore(oldest)) {
                retain(read());
                return;
            }
        }
        for (String sidecar : sidecars()) {
            Fs.Stat stat = fs.lstat(fs.child(directory, sidecar));
            if (stat != null) total += stat.size;
        }
        if (total > MAX_BYTES) retain(read());
    }

    /**
     * Drops old or over-budget day files with the sidecars of their jobs. A day file that holds unfinished
     * work, and the sidecars of its jobs, always stay.
     */
    public void retain(List<Job> jobs) throws IOException {
        Set<String> unfinished = new HashSet<>();
        Map<String, String> dayOf = new HashMap<>();
        for (Job job : jobs) {
            dayOf.put(job.id, job.dayFile);
            if (!job.finished() || job.ended == 0 || active(job)) unfinished.add(job.dayFile);
        }
        Map<String, List<String>> sidecarsOf = new HashMap<>();
        Map<String, Long> sizes = new LinkedHashMap<>();
        long total = 0;
        long cutoff = clock.getAsLong() - 30L * 24 * 60 * 60 * 1000;
        for (String name : sidecars()) {
            String path = fs.child(directory, name);
            Fs.Stat stat = fs.lstat(path);
            if (stat == null) continue;
            String day = dayOf.get(name.substring(0, 32));
            if (day != null) {
                sidecarsOf.computeIfAbsent(day, key -> new ArrayList<>()).add(path);
                sizes.merge(day, stat.size, Long::sum);
                total += stat.size;
            } else if (stat.mtime.toMillis() < cutoff) {
                // No PLAN refers to it: the process stopped between the sidecar and its PLAN line.
                fs.unlink(path);
            }
        }
        List<String> days = dayFiles();
        for (String name : days) {
            String path = fs.child(directory, name);
            Fs.Stat stat = fs.lstat(path);
            if (stat == null) continue;
            total += stat.size;
            sizes.merge(path, stat.size, Long::sum);
        }
        LocalDate oldest = day(clock.getAsLong()).minusDays(30);
        for (String name : days) {
            String path = fs.child(directory, name);
            Long size = sizes.get(path);
            if (size == null || unfinished.contains(path)) continue;
            LocalDate date = LocalDate.parse(name.substring(0, 8), DAY);
            if (date.isBefore(oldest) || total > MAX_BYTES) {
                fs.unlink(path);
                for (String sidecar : sidecarsOf.getOrDefault(path, Collections.emptyList())) fs.unlink(sidecar);
                total -= size;
            }
        }
    }

    private List<String> sidecars() throws IOException {
        if (fs.lstat(directory) == null) return Collections.emptyList();
        List<String> files = new ArrayList<>();
        for (String name : fs.list(directory)) if (name.matches("[0-9a-f]{32}-[0-9]+\\.list")) files.add(name);
        Collections.sort(files);
        return files;
    }

    private List<String> dayFiles() throws IOException {
        Fs.Stat folder = fs.lstat(directory);
        if (folder == null) return Collections.emptyList();
        List<String> files = new ArrayList<>();
        for (String name : fs.list(directory)) {
            if (!name.matches("[0-9]{8}\\.jsonl")) continue;
            try {
                LocalDate.parse(name.substring(0, 8), DAY);
            } catch (java.time.DateTimeException ignored) {
                // Ignore files outside the journal naming scheme.
                continue;
            }
            Fs.Stat stat = fs.lstat(fs.child(directory, name));
            if (stat == null) continue;
            if (stat.type != Fs.Type.FILE) {
                warning.accept("Skipped journal entry that is not a regular file: " + name);
                continue;
            }
            files.add(name);
        }
        Collections.sort(files);
        return files;
    }

    private List<Job> readFile(String file) throws IOException {
        Map<String, Job> byId = new LinkedHashMap<>();
        forEachRecord(file, record -> readRecord(file, byId, record));
        return new ArrayList<>(byId.values());
    }

    private void forEachRecord(String file, Consumer<Map<String, Object>> consumer) throws IOException {
        Fs.Stat stat = fs.lstat(file);
        if (stat == null || stat.type != Fs.Type.FILE) throw new IOException("Invalid journal file: " + file);
        try (InputStream stream = new BufferedInputStream(fs.openRead(file, stat, true))) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int b; (b = stream.read()) != -1;) {
                if (b != '\n') {
                    line.write(b);
                    continue;
                }
                try {
                    consumer.accept(JournalJson.decode(new String(line.toByteArray(), StandardCharsets.UTF_8)));
                } catch (RuntimeException ignored) {
                    // Torn records and unrecognized fields or values cannot advance a job.
                }
                line.reset();
            }
        }
    }

    private static final int SIDECAR_CHUNK = 1000;

    String sidecarName(Item item) { return item.job.id + "-" + item.number + ".list"; }

    /** Appends one entry per line with a fresh generation, synced before the record that will refer to it. */
    private Map<String, Object> writeSidecar(Item item, String kind, Map<String, ?> entries) {
        String name = sidecarName(item);
        String gen = Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong())
                + Long.toHexString(clock.getAsLong());
        StringBuilder chunk = new StringBuilder();
        int lines = 0;
        for (Map.Entry<String, ?> entry : entries.entrySet()) {
            chunk.append(JournalJson.encode(fields("g", gen, "k", kind, "p", entry.getKey(), "v", entry.getValue())))
                    .append('\n');
            if (++lines % SIDECAR_CHUNK == 0) {
                append(fs.child(directory, name), chunk.toString());
                chunk.setLength(0);
            }
        }
        if (chunk.length() > 0) append(fs.child(directory, name), chunk.toString());
        return fields("file", name, "gen", gen, "count", entries.size());
    }

    /** Only the lines of the referenced generation count; any other count than the recorded one is an error. */
    private Map<String, Object> readSidecar(Item item, Map<String, Object> ref, String kind) throws IOException {
        if (ref == null || !sidecarName(item).equals(ref.get("file"))) {
            throw new IOException("Missing journal sidecar for " + item.trashId);
        }
        String gen = string(ref, "gen");
        long count = number(ref, "count");
        Map<String, Object> entries = new LinkedHashMap<>();
        boolean[] duplicate = {false};
        String path = fs.child(directory, string(ref, "file"));
        if (fs.lstat(path) == null) throw new IOException("Missing journal sidecar: " + path);
        forEachRecord(path, line -> {
            if (!gen.equals(line.get("g")) || !kind.equals(line.get("k"))) return;
            String key = (String) line.get("p");
            if (key == null || entries.put(key, line.get("v")) != null) duplicate[0] = true;
        });
        if (duplicate[0] || entries.size() != count) throw new IOException("Incomplete journal sidecar: " + path);
        return entries;
    }

    private static Map<String, Object> sidecarRef(Object value) {
        Map<String, Object> ref = object(value);
        if (!(ref.get("file") instanceof String) || !(ref.get("gen") instanceof String)
                || !(ref.get("count") instanceof Number)) throw new IllegalArgumentException("Invalid sidecar reference");
        return ref;
    }

    private void readRecord(String file, Map<String, Job> byId, Map<String, Object> record) {
        String id = string(record, "opId");
        String kind = string(record, "kind");
        if ("PLAN".equals(kind)) {
            if (id == null || !id.matches("[0-9a-f]{32}") || byId.containsKey(id)) return;
            List<Source> sources = new ArrayList<>();
            List<Map<String, Object>> planned = new ArrayList<>();
            for (Object object : (List<?>) record.get("items")) {
                Map<String, Object> item = object(object);
                Map<String, Fs.Stat> tree = readTree(item.get("manifest"));
                sources.add(new Source(string(item, "source"), string(item, "volume"), flag(item, "removable"),
                        PathKind.valueOf(string(item, "pathKind")), tree, string(item, "refused")));
                planned.add(item);
                if (!VerifiedCopy.partName(id, sources.size() - 1).equals(string(item, "temp"))) return;
            }
            Job job = new Job(file, id, string(record, "owner"), string(record, "mode"),
                    string(record, "destination"), string(record, "volume"), flag(record, "removable"),
                    number(record, "at"), readStat(record.get("parent")), sources);
            for (int i = 0; i < planned.size(); i++) {
                Map<String, Object> item = planned.get(i);
                if (!item.containsKey("manifestRef")) continue;
                Item restored = job.items.get(i);
                if (!restored.folder) return;
                restored.tree = null;
                restored.treeRef = sidecarRef(item.get("manifestRef"));
                restored.fileCount = number(item, "files");
                restored.byteCount = number(item, "bytes");
            }
            byId.put(id, job);
            return;
        }
        Job job = byId.get(id);
        if (job == null) return;
        if ("DONE".equals(kind)) {
            if (job.finished()) job.ended = number(record, "at");
        } else if ("STATE".equals(kind) || "RECOVERY_RESULT".equals(kind) || "RECOVERY_ATTEMPT".equals(kind)) {
            job.items.get(Math.toIntExact(number(record, "item"))).apply(record);
        }
    }

    private void append(String file, Map<String, Object> record) {
        append(file, JournalJson.encode(record) + "\n");
    }

    private void append(String file, String lines) {
        try {
            fs.appendJournal(file, lines.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new WriteFailure(e);
        }
    }

    private static LocalDate day(long at) { return Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC).toLocalDate(); }
    static boolean safeName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..") && name.indexOf('/') < 0
                && name.indexOf(0) < 0 && name.equals(new File(name).getName());
    }

    static Map<String, Object> fields(Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) map.put((String) values[i], values[i + 1]);
        return map;
    }

    private static Object stat(Fs.Stat stat) {
        return stat == null ? null : fields("type", stat.type.name(), "size", stat.size,
                "mtime", stat.mtime.toInstant().toString(), "inode", stat.inode, "device", stat.device);
    }

    private static Map<String, Fs.Stat> readTree(Object value) {
        Map<String, Fs.Stat> tree = new LinkedHashMap<>();
        object(value).forEach((key, stat) -> tree.put(key, readStat(stat)));
        return tree;
    }

    private static Fs.Stat readStat(Object value) {
        if (value == null) return null;
        Map<String, Object> map = object(value);
        return new Fs.Stat(Fs.Type.valueOf(string(map, "type")), number(map, "size"),
                FileTime.from(Instant.parse(string(map, "mtime"))), number(map, "inode"), number(map, "device"));
    }

    private static Map<String, String> readHashes(Object value) {
        Map<String, String> hashes = new LinkedHashMap<>();
        object(value).forEach((key, digest) -> hashes.put(key, (String) digest));
        return hashes;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) { return (Map<String, Object>) value; }
    private static String string(Map<String, Object> map, String key) { return (String) map.get(key); }
    private static long number(Map<String, Object> map, String key) { return ((Number) map.get(key)).longValue(); }
    private static boolean flag(Map<String, Object> map, String key) { return Boolean.TRUE.equals(map.get(key)); }
}

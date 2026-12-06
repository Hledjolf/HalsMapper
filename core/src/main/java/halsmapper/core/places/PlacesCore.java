package halsmapper.core.places;

import halsmapper.core.markers.Clock;
import halsmapper.core.markers.MarkerBook;
import halsmapper.core.work.Slice;
import halsmapper.core.work.Stepper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code halsmapper.places} contract's logic, shared by every caller (contract §1-§6). {@link #bind} gives
 * each mod its own {@link ModPlaces}. Work behind handles runs as {@link Stepper}s that the adapter takes with
 * {@link #drainJobs()} and submits to CommandDeck's work slicer; nothing here schedules anything.
 *
 * <p>Handle lifetimes go by {@link Clock} (contract §1.2): a handle that reports no progress for
 * {@link #HANDLE_LIMIT_MS}, or runs longer than {@link #HANDLE_MAX_MS} in all, ends {@code failed: timeout}. A
 * finished handle's answer is kept for {@link #KEEP_MS}, then dropped. While pending, {@code poll} carries the job's
 * last reported progress.
 */
public final class PlacesCore {
    public static final String CONTRACT = "halsmapper.places";
    public static final String VERSION = "1.1";
    /** A handle with no progress for this long times out. */
    public static final long HANDLE_LIMIT_MS = 30000;
    /** A progressing handle may run this long in all. */
    public static final long HANDLE_MAX_MS = 300000;
    public static final long KEEP_MS = 60000;

    final MarkerBook book;
    final Clock clock;
    final Searches.Worlds worlds;
    final List<Searches.SiteSearch> siteSearches = new ArrayList<>();
    Searches.PrefabSearch prefabSearch;
    Searches.SiteDescriber siteDescriber;
    Searches.RouteDescriber routeDescriber;
    Searches.NearestSearch nearestSearch;
    Searches.RouteSearch routeSearch;
    Searches.MarkSuggester markSuggester;
    /** Operator setting: may mods ask {@code findNearest} for buried ores and blocks ({@code exposed: false})? */
    public boolean modsSeeBuried;

    private final Map<String, Entry> handles = new LinkedHashMap<>();
    private final List<Stepper> newJobs = new ArrayList<>();
    private long nextHandle = 1;

    /** One handle's state. */
    static final class Entry {
        final String id;
        final String modId;
        final long started;
        long lastProgressAt;
        long done = -1;
        long total = -1;
        PlaceJob job;
        Answer answer = Answer.pending();
        long doneAt;
        boolean cancelled;
        /** The call, for the log line (HM-D045); may be null. */
        String what;

        Entry(String id, String modId, long started) {
            this.id = id;
            this.modId = modId;
            this.started = started;
            this.lastProgressAt = started;
        }
    }

    public PlacesCore(MarkerBook book, Clock clock, Searches.Worlds worlds) {
        this.book = book;
        this.clock = clock;
        this.worlds = worlds;
    }

    public MarkerBook book() {
        return book;
    }

    /**
     * Registers a site search. Searches that honour {@code reachable} (the network) come first, so when two answer
     * the same kind the network wins (contract §4: the simple cave-entrance detector answers only when the network
     * can't).
     */
    public void addSiteSearch(Searches.SiteSearch s) {
        if (s.reachable()) {
            int i = 0;
            while (i < siteSearches.size() && siteSearches.get(i).reachable()) i++;
            siteSearches.add(i, s);
        } else {
            siteSearches.add(s);
        }
    }

    public void setPrefabSearch(Searches.PrefabSearch s) {
        prefabSearch = s;
    }

    public void setSiteDescriber(Searches.SiteDescriber d) {
        siteDescriber = d;
    }

    public void setRouteDescriber(Searches.RouteDescriber d) {
        routeDescriber = d;
    }

    public void setNearestSearch(Searches.NearestSearch s) {
        nearestSearch = s;
    }

    public void setRouteSearch(Searches.RouteSearch s) {
        routeSearch = s;
    }

    public void setMarkSuggester(Searches.MarkSuggester s) {
        markSuggester = s;
    }

    /** The {@code Places} for one mod; {@code modId} is its id, verbatim (contract §2). */
    public ModPlaces bind(String modId) {
        return new ModPlaces(this, modId);
    }

    /** Site kinds answered now, sorted. */
    public List<String> siteKinds() {
        List<String> out = new ArrayList<>();
        for (Searches.SiteSearch s : siteSearches) {
            for (String k : s.kinds()) {
                if (!out.contains(k)) out.add(k);
            }
        }
        out.sort(null);
        return out;
    }

    public Map<String, Object> capabilities() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contract", CONTRACT);
        m.put("version", VERSION);
        m.put("markers", Boolean.TRUE);
        m.put("markers.vague", book.settings.vagueMode);
        m.put("sites", new ArrayList<Object>(siteKinds()));
        m.put("prefabs", prefabSearch != null);
        m.put("nearest", nearestSearch == null ? new ArrayList<Object>() : new ArrayList<Object>(nearestSearch.kinds()));
        m.put("route", routeSearch != null);
        // Contract 1.1 (HM-D062): findRoute's answers carry trail; the registerHuntStarter slot exists.
        m.put("route.trail", routeSearch != null);
        m.put("huntStarter", Boolean.TRUE);
        if (nearestSearch != null && nearestSearch.liveSpawners()) m.put("spawners", "live");
        m.put("marks", markSuggester != null);
        m.put("describeSite", siteDescriber == null ? new ArrayList<Object>() : new ArrayList<Object>(siteDescriber.styles()));
        m.put("describeRoute", routeDescriber == null ? new ArrayList<Object>() : new ArrayList<Object>(routeDescriber.styles()));
        return m;
    }

    // ---------------------------------------------------------------------------------------------------
    // Handles
    // ---------------------------------------------------------------------------------------------------

    /** A handle that's already answered. */
    String answered(String modId, Answer a) {
        return answered(modId, null, a);
    }

    String answered(String modId, String what, Answer a) {
        Entry e = newEntry(modId);
        e.what = what;
        e.answer = a;
        e.doneAt = clock.nowMillis();
        logIfEmpty(e, null);
        return e.id;
    }

    /**
     * Where a {@code none} or {@code failed} answer is written, one line each: caller, call, answer, why (HM-D045;
     * contract §1.2, "logged by Hal's Mapper too"). The adapter points it at the server log.
     */
    public java.util.function.Consumer<String> log = line -> { };

    /** The {@code registerHuntStarter} slot (contract 1.1, section 6c); the adapter keeps the API's starter in it. */
    public final StarterSlot<Object> huntStarter = new StarterSlot<>(line -> log.accept(line));

    private void logIfEmpty(Entry e, String why) {
        Answer a = e.answer;
        if (!Answer.NONE.equals(a.status) && !Answer.FAILED.equals(a.status)) return;
        StringBuilder b = new StringBuilder("places: ").append(e.modId).append(' ').append(e.id).append(' ');
        b.append(e.what == null ? "(call)" : e.what).append(" -> ").append(a.status);
        if (a.reason != null) b.append(' ').append(a.reason);
        if (a.field != null) b.append(" (").append(a.field).append(')');
        if (a.why != null) b.append(' ').append(a.why);
        if (why != null && !why.isEmpty()) b.append(": ").append(why);
        try {
            log.accept(b.toString());
        } catch (RuntimeException ignored) {
            // A log that throws must never change an answer.
        }
    }

    /** A handle whose answer comes from a job. */
    String started(String modId, PlaceJob job) {
        return started(modId, null, job);
    }

    String started(String modId, String what, PlaceJob job) {
        Entry e = newEntry(modId);
        e.what = what;
        e.job = job;
        newJobs.add(new HandleStep(e));
        return e.id;
    }

    private Entry newEntry(String modId) {
        sweep();
        Entry e = new Entry("hm-h" + nextHandle++, modId, clock.nowMillis());
        handles.put(e.id, e);
        return e;
    }

    /** Jobs started since the last call, for the adapter to submit (or tests to run). */
    public List<Stepper> drainJobs() {
        List<Stepper> out = new ArrayList<>(newJobs);
        newJobs.clear();
        return out;
    }

    Answer poll(String modId, String handle) {
        sweep();
        Entry e = handle == null ? null : handles.get(handle);
        if (e == null || !e.modId.equals(modId)) return Answer.failed("badArgument", "handle");
        timeout(e);
        if (!e.answer.done() && e.done >= 0) return Answer.pending(e.done, e.total);
        return e.answer;
    }

    void cancel(String modId, String handle) {
        Entry e = handle == null ? null : handles.get(handle);
        if (e == null || !e.modId.equals(modId)) return;
        e.cancelled = true;
        handles.remove(handle);
    }

    private void timeout(Entry e) {
        long now = clock.nowMillis();
        if (!e.answer.done() && (now - e.lastProgressAt > HANDLE_LIMIT_MS || now - e.started > HANDLE_MAX_MS)) {
            e.answer = Answer.failed("timeout", null);
            e.doneAt = clock.nowMillis();
            e.cancelled = true;
            logIfEmpty(e, e.job == null ? null : e.job.why());
        }
    }

    /** Times out overdue handles and drops answers older than {@link #KEEP_MS}. Called by every handle call. */
    public void sweep() {
        long now = clock.nowMillis();
        List<String> gone = new ArrayList<>();
        for (Entry e : handles.values()) {
            timeout(e);
            if (e.answer.done() && now - e.doneAt > KEEP_MS) gone.add(e.id);
        }
        for (String id : gone) handles.remove(id);
    }

    /** Handles held now (pending or answered and not yet dropped). */
    public int handleCount() {
        return handles.size();
    }

    /**
     * The job's slice, watching its progress reports: a report that differs from the last counts as progress
     * (contract §1.2, "no progress for 30 s").
     */
    private final class Watched implements Slice {
        private final Slice inner;
        private final Entry e;

        Watched(Slice inner, Entry e) {
            this.inner = inner;
            this.e = e;
        }

        @Override
        public boolean expired() {
            return inner.expired();
        }

        @Override
        public void progress(long done, long total) {
            inner.progress(done, total);
            // Any change counts: a job with phases may start its count again for the next phase.
            if (done != e.done || total != e.total) e.lastProgressAt = clock.nowMillis();
            e.done = done;
            e.total = total;
        }

        // The survey's jobs compute on workers (V1.1 §2.9.3): the runner's worker calls must reach them.
        @Override
        public long microsLeft() {
            return inner.microsLeft();
        }

        @Override
        public boolean workersAvailable() {
            return inner.workersAvailable();
        }

        @Override
        public boolean workerRoom() {
            return inner.workerRoom();
        }

        @Override
        public Object result() {
            return inner.result();
        }
    }

    /** Runs a handle's job and records its answer. */
    private final class HandleStep implements Stepper {
        private final Entry e;

        HandleStep(Entry e) {
            this.e = e;
        }

        @Override
        public Status step(Slice slice) {
            if (e.cancelled || e.answer.done()) return Status.DONE;
            timeout(e);
            if (e.answer.done()) return Status.DONE;
            Status s = e.job.step(new Watched(slice, e));
            // A job computing on a worker (the survey's analysis and stitching) passes its computation through.
            // Handing work to a worker is progress: the 30 s limit is for a stalled handle (contract §1.2).
            if (s == Status.COMPUTE) e.lastProgressAt = clock.nowMillis();
            if (s == Status.CONTINUE || s == Status.COMPUTE) return s;
            e.doneAt = clock.nowMillis();
            if (s == Status.FAILED) {
                e.answer = Answer.failed("internal", null);
                String f = e.job.failure();
                String w = e.job.why();
                logIfEmpty(e, f == null ? w : w == null ? f : f + "; " + w);
                return Status.DONE;
            }
            Object r = e.job.result();
            boolean empty = r == null || (r instanceof List && ((List<?>) r).isEmpty());
            e.answer = empty ? Answer.none(Answer.NOTHING_MATCHED, e.job.surveyed()) : Answer.ok(r);
            String w = e.job.why();
            if (empty && e.answer.surveyed >= 0) w = (w == null ? "" : w + "; ") + e.answer.surveyed + "% of the area surveyed";
            logIfEmpty(e, w);
            if (!empty && e.job.said() != null) {
                try {
                    log.accept(e.what + ": " + e.job.said());
                } catch (RuntimeException x) {
                    // A log that throws must never change an answer.
                }
            }
            return Status.DONE;
        }

        @Override
        public String failure() {
            return e.job.failure();
        }

        @Override
        public java.util.function.Supplier<Object> computation() {
            return e.job.computation();
        }
    }
}

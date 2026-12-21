package se.lublin.mumla.map;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.osmdroid.config.Configuration;
import org.osmdroid.config.IConfigurationProvider;
import org.osmdroid.tileprovider.MapTileProviderBase;
import org.osmdroid.tileprovider.modules.IArchiveFile;
import org.osmdroid.tileprovider.modules.MBTilesFileArchive;
import org.osmdroid.tileprovider.modules.MapTileApproximater;
import org.osmdroid.tileprovider.modules.MapTileDownloader;
import org.osmdroid.tileprovider.modules.MapTileFileArchiveProvider;
import org.osmdroid.tileprovider.modules.MapTileModuleProviderBase;
import org.osmdroid.tileprovider.modules.MapTileSqlCacheProvider;
import org.osmdroid.tileprovider.modules.NetworkAvailabliltyCheck;
import org.osmdroid.tileprovider.modules.SqlTileWriter;
import org.osmdroid.tileprovider.tilesource.ITileSource;
import org.osmdroid.tileprovider.tilesource.TileSourcePolicy;
import org.osmdroid.tileprovider.tilesource.XYTileSource;
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver;
import org.osmdroid.util.BoundingBox;
import org.osmdroid.util.GeoPoint;
import org.osmdroid.views.CustomZoomButtonsController;
import org.osmdroid.views.MapView;
import org.osmdroid.views.overlay.FolderOverlay;
import org.osmdroid.views.overlay.Marker;
import org.osmdroid.views.overlay.Polygon;
import org.osmdroid.views.overlay.Polyline;
import org.osmdroid.views.overlay.TilesOverlay;
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider;
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay;

import java.io.File;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import se.lublin.humla.protobuf.Mumble;
import se.lublin.mumla.BuildConfig;
import se.lublin.mumla.R;
import se.lublin.mumla.location.LocationPermissions;

/**
 * Phone-only map: every member's last position with presence and staleness, today's tracks,
 * OpenTopoMap with the OpenSnowMap pistes on top (offline MBTiles first, online fill), and
 * "locate now". Works without a connection, showing what the location book already holds.
 */
public class MapFragment extends Fragment {
    private static final String TAG = "MapFragment";

    private static final long TICK_MS = 1000;
    private static final double MIN_ZOOM = 3.0;
    private static final double MAX_ZOOM = 18.0;
    private static final double START_ZOOM = 4.0;
    private static final GeoPoint START_CENTER = new GeoPoint(35.0, 115.0);
    /** Zoom used when everyone is at (nearly) one spot; also the cap when fitting several people. */
    private static final double FIT_MAX_ZOOM = 15.0;
    private static final double SAME_SPOT_DEGREES = 0.001;

    private static final int TILE_POLICY = TileSourcePolicy.FLAG_NO_BULK
            | TileSourcePolicy.FLAG_NO_PREVENTIVE
            | TileSourcePolicy.FLAG_USER_AGENT_MEANINGFUL;

    /**
     * MBTilesFileArchive ignores the tile source name, so these names only key the online cache.
     * Rows in the archive are TMS order; MBTilesFileArchive flips them (2^z - 1 - y).
     */
    static final ITileSource TOPO_SOURCE = new XYTileSource("OpenTopoMap", 0, 17, 256, ".png",
            new String[]{
                    "https://a.tile.opentopomap.org/",
                    "https://b.tile.opentopomap.org/",
                    "https://c.tile.opentopomap.org/"},
            "© OpenStreetMap contributors · OpenTopoMap (CC-BY-SA)",
            new TileSourcePolicy(2, TILE_POLICY));
    static final ITileSource SNOW_SOURCE = new XYTileSource("OpenSnowMapPistes", 0, 18, 256, ".png",
            new String[]{"https://tiles.opensnowmap.org/pistes/"},
            "© OpenStreetMap contributors · OpenSnowMap (CC-BY-SA)",
            new TileSourcePolicy(2, TILE_POLICY));

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("M/d HH:mm", Locale.ROOT);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter FULL_TIME = DateTimeFormatter.ofPattern("M/d HH:mm:ss", Locale.ROOT);

    /** Opens the offline archives off the main thread. */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "map-tiles");
        t.setDaemon(true);
        return t;
    });

    /** One member's overlays. */
    private static final class PersonView {
        Marker marker;
        Polygon accuracy;
        Polyline track;
        LocationBook.Person person;
        int iconColor;
        String iconText;
        boolean hasAccuracy;
        int trackSize;
    }

    private record MarkerIcon(BitmapDrawable drawable, float anchorV) { }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, PersonView> views = new HashMap<>();
    /** Tracks the user switched off; memory only. */
    private final Set<String> hiddenTracks = new HashSet<>();
    /** The book's people as of the last book change; the tick reuses it instead of copying again. */
    private List<LocationBook.Person> people = List.of();
    private final Runnable onBookChanged = () -> render(true);
    /**
     * Ages and presence move with the clock: re-check them every second, but redraw the map only
     * when a label or colour actually changed. The countdown is just the button's text.
     */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render(false);
            updateLocateButton();
            handler.postDelayed(this, TICK_MS);
        }
    };

    private MapView mapView;
    private Button locateButton;
    private FolderOverlay accuracyLayer;
    private FolderOverlay trackLayer;
    private FolderOverlay markerLayer;
    private MyLocationNewOverlay myLocation;
    private boolean fittedToPeople;
    /** Bumped when the view goes away, so late tile-layer setup is dropped. */
    private int viewGeneration;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        configureOsmdroid(requireContext());
        return inflater.inflate(R.layout.fragment_map, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        mapView = view.findViewById(R.id.map_view);
        // Until the offline-aware providers are ready, the default provider fetches the right tiles.
        mapView.setTileSource(TOPO_SOURCE);
        mapView.setTilesScaledToDpi(true);
        mapView.setMultiTouchControls(true);
        mapView.getZoomController().setVisibility(CustomZoomButtonsController.Visibility.NEVER);
        mapView.setMinZoomLevel(MIN_ZOOM);
        mapView.setMaxZoomLevel(MAX_ZOOM);
        mapView.getController().setZoom(START_ZOOM);
        mapView.getController().setCenter(START_CENTER);

        accuracyLayer = new FolderOverlay();
        trackLayer = new FolderOverlay();
        markerLayer = new FolderOverlay();
        mapView.getOverlays().add(accuracyLayer);
        mapView.getOverlays().add(trackLayer);
        mapView.getOverlays().add(markerLayer);

        myLocation = new MyLocationNewOverlay(new GpsMyLocationProvider(requireContext()), mapView);
        Bitmap dot = blueDot();
        myLocation.setPersonIcon(dot);
        myLocation.setDirectionIcon(dot);
        myLocation.setPersonAnchor(0.5f, 0.5f);
        myLocation.setDirectionAnchor(0.5f, 0.5f);
        mapView.getOverlays().add(myLocation);

        locateButton = view.findViewById(R.id.map_locate_now);
        locateButton.setOnClickListener(v -> onLocateNow());
        view.findViewById(R.id.map_tracks).setOnClickListener(v -> showTrackChooser());

        fittedToPeople = false;
        loadTileLayers();
        render(true);
        updateLocateButton();
    }

    @Override
    public void onResume() {
        super.onResume();
        mapView.onResume();
        if (hasLocationPermission()) {
            myLocation.enableMyLocation();
        }
        MapState.get().addListener(onBookChanged);
        MapState.get().subscription().setVisible(true);
        render(true);
        updateLocateButton();
        handler.postDelayed(tick, TICK_MS);
    }

    @Override
    public void onPause() {
        handler.removeCallbacks(tick);
        MapState.get().removeListener(onBookChanged);
        MapState.get().subscription().setVisible(false);
        myLocation.disableMyLocation();
        mapView.onPause();
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        viewGeneration++;
        views.clear();
        mapView.onDetach();
        mapView = null;
        locateButton = null;
        accuracyLayer = null;
        trackLayer = null;
        markerLayer = null;
        myLocation = null;
        super.onDestroyView();
    }

    /** Must run before the MapView is inflated: User-Agent and app-private cache, no storage permission. */
    private static void configureOsmdroid(Context context) {
        IConfigurationProvider config = Configuration.getInstance();
        config.setUserAgentValue("RustPTT/" + BuildConfig.VERSION_NAME);
        File base = context.getExternalFilesDir("osmdroid");
        if (base == null) {
            base = new File(context.getFilesDir(), "osmdroid");
        }
        config.setOsmdroidBasePath(base);
        config.setOsmdroidTileCache(new File(base, "tiles"));
    }

    /**
     * osmdroid's GpsMyLocationProvider listens to both the gps and network providers and skips one it
     * may not use, so COARSE is enough to show the own-position dot.
     */
    private boolean hasLocationPermission() {
        return LocationPermissions.hasAny(requireContext());
    }

    // ---- Tile layers ----

    private void loadTileLayers() {
        final Context app = requireContext().getApplicationContext();
        final int generation = viewGeneration;
        IO.execute(() -> {
            File external = app.getExternalFilesDir(null);
            File tilesDir = external != null ? new File(external, "tiles") : null;
            IArchiveFile topo = openArchive(TileArchives.topo(tilesDir));
            IArchiveFile snow = openArchive(TileArchives.snow(tilesDir));
            handler.post(() -> {
                if (generation != viewGeneration || mapView == null) {
                    closeArchive(topo);
                    closeArchive(snow);
                    return;
                }
                mapView.setTileProvider(tileProvider(app, TOPO_SOURCE, topo));
                MapTileProviderBase pistesProvider = tileProvider(app, SNOW_SOURCE, snow);
                // setTileProvider wires this only for the base layer; without it a piste tile
                // that finishes loading would not show until something else redraws the map.
                pistesProvider.getTileRequestCompleteHandlers().add(mapView.getTileRequestCompleteHandler());
                TilesOverlay pistes = new TilesOverlay(pistesProvider, app);
                pistes.setLoadingBackgroundColor(Color.TRANSPARENT);
                pistes.setLoadingLineColor(Color.TRANSPARENT);
                mapView.getOverlays().add(0, pistes);
                mapView.invalidate();
            });
        });
    }

    /** Offline archive first, then the online cache, then lower-zoom approximation, then download. */
    private static MapTileProviderBase tileProvider(Context app, ITileSource source, @Nullable IArchiveFile archive) {
        SimpleRegisterReceiver receiver = new SimpleRegisterReceiver(app);
        List<MapTileModuleProviderBase> modules = new ArrayList<>();
        MapTileApproximater approximater = new MapTileApproximater();
        if (archive != null) {
            MapTileFileArchiveProvider offline =
                    new MapTileFileArchiveProvider(receiver, source, new IArchiveFile[]{archive});
            modules.add(offline);
            approximater.addProvider(offline);
        }
        MapTileSqlCacheProvider cache = new MapTileSqlCacheProvider(receiver, source);
        modules.add(cache);
        approximater.addProvider(cache);
        modules.add(approximater);
        NetworkAvailabliltyCheck network = new NetworkAvailabliltyCheck(app);
        modules.add(new MapTileDownloader(source, new SqlTileWriter(), network));
        return new DowngradeAwareTileProvider(source, receiver,
                modules.toArray(new MapTileModuleProviderBase[0]), network);
    }

    /**
     * Opened directly rather than through ArchiveFileFactory, which instantiates by reflection
     * (a constructor R8 could strip).
     */
    @Nullable
    private static IArchiveFile openArchive(@Nullable File file) {
        if (file == null) return null;
        try {
            return MBTilesFileArchive.getDatabaseFileArchive(file);
        } catch (Exception e) {
            Log.w(TAG, "cannot open offline tiles " + file, e);
            return null;
        }
    }

    private static void closeArchive(@Nullable IArchiveFile archive) {
        if (archive != null) archive.close();
    }

    // ---- Members ----

    /**
     * Updates the overlays and redraws the map only if something visible changed.
     *
     * @param dataChanged the book changed: re-read it and also refresh tracks and accuracy circles;
     *                    otherwise only the time-dependent parts (colour, age text, track visibility).
     */
    private void render(boolean dataChanged) {
        if (mapView == null) return;
        if (dataChanged) {
            people = MapState.get().book().people();
        }
        boolean changed = dataChanged;
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        Set<String> present = new HashSet<>();
        List<GeoPoint> positions = new ArrayList<>();
        for (LocationBook.Person p : people) {
            Mumble.RustpttFix fix = p.lastFix();
            if (fix == null) continue;
            present.add(p.name());
            PersonView pv = views.get(p.name());
            boolean created = pv == null;
            if (created) {
                pv = createPersonView(p.name());
            }
            pv.person = p;
            GeoPoint at = geoPoint(fix);
            positions.add(at);

            boolean online = PresenceRules.isOnline(p, now);
            boolean stale = PresenceRules.isPositionStale(fix, now);
            int color = MapDisplay.markerColor(p.name(), online, stale);
            String text = snippet(p, online, stale, now, zone);
            pv.marker.setPosition(at);
            pv.marker.setSnippet(text);
            if (created || color != pv.iconColor || !text.equals(pv.iconText)) {
                MarkerIcon icon = markerIcon(p.name(), text, color);
                pv.marker.setIcon(icon.drawable());
                pv.marker.setAnchor(0.5f, icon.anchorV());
                pv.iconColor = color;
                pv.iconText = text;
                changed = true;
            }
            pv.accuracy.getFillPaint().setColor((color & 0x00FFFFFF) | 0x30000000);
            pv.accuracy.getOutlinePaint().setColor((color & 0x00FFFFFF) | 0x90000000);

            if (dataChanged || created) {
                double radius = MapDisplay.accuracyMeters(fix);
                pv.hasAccuracy = radius > 0;
                if (pv.hasAccuracy) {
                    pv.accuracy.setPoints(Polygon.pointsAsCircle(at, radius));
                }
                List<GeoPoint> trackPoints = new ArrayList<>();
                for (Mumble.RustpttFix f : MapDisplay.todaysTrack(p.track(), now, zone)) {
                    trackPoints.add(geoPoint(f));
                }
                pv.track.setPoints(trackPoints);
                pv.trackSize = trackPoints.size();
            }
            if (pv.accuracy.isEnabled() != pv.hasAccuracy) {
                pv.accuracy.setEnabled(pv.hasAccuracy);
                changed = true;
            }
            boolean showTrack = !hiddenTracks.contains(p.name()) && pv.trackSize >= 2;
            if (pv.track.isEnabled() != showTrack) {
                pv.track.setEnabled(showTrack);
                changed = true;
            }
        }
        for (Iterator<Map.Entry<String, PersonView>> it = views.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, PersonView> e = it.next();
            if (!present.contains(e.getKey())) {
                markerLayer.remove(e.getValue().marker);
                accuracyLayer.remove(e.getValue().accuracy);
                trackLayer.remove(e.getValue().track);
                it.remove();
                changed = true;
            }
        }
        if (!fittedToPeople && !positions.isEmpty()) {
            fittedToPeople = true;
            fitTo(positions);
            changed = true;
        }
        if (changed) {
            mapView.invalidate();
        }
    }

    private PersonView createPersonView(String name) {
        PersonView pv = new PersonView();
        float dp = getResources().getDisplayMetrics().density;

        pv.accuracy = new Polygon();
        pv.accuracy.getOutlinePaint().setStrokeWidth(dp);
        accuracyLayer.add(pv.accuracy);

        pv.track = new Polyline();
        pv.track.getOutlinePaint().setColor((MapDisplay.personColor(name) & 0x00FFFFFF) | 0xCC000000);
        pv.track.getOutlinePaint().setStrokeWidth(4 * dp);
        pv.track.getOutlinePaint().setStrokeCap(Paint.Cap.ROUND);
        pv.track.getOutlinePaint().setStrokeJoin(Paint.Join.ROUND);
        trackLayer.add(pv.track);

        pv.marker = new Marker(mapView);
        pv.marker.setTitle(name);
        pv.marker.setOnMarkerClickListener((m, mv) -> {
            PersonView current = views.get(name);
            if (current != null) showDetails(current.person);
            return true;
        });
        markerLayer.add(pv.marker);
        views.put(name, pv);
        return pv;
    }

    private void fitTo(List<GeoPoint> positions) {
        Runnable fit = () -> {
            if (mapView == null) return;
            BoundingBox box = BoundingBox.fromGeoPoints(positions);
            if (box.getLatitudeSpan() < SAME_SPOT_DEGREES && box.getLongitudeSpanWithDateLine() < SAME_SPOT_DEGREES) {
                mapView.getController().setZoom(FIT_MAX_ZOOM);
                mapView.getController().setCenter(box.getCenterWithDateLine());
            } else {
                int padding = (int) (48 * getResources().getDisplayMetrics().density);
                mapView.zoomToBoundingBox(box, false, padding, FIT_MAX_ZOOM, null);
            }
        };
        if (mapView.isLayoutOccurred()) {
            fit.run();
        } else {
            mapView.addOnFirstLayoutListener((v, left, top, right, bottom) -> fit.run());
        }
    }

    private static GeoPoint geoPoint(Mumble.RustpttFix f) {
        return new GeoPoint(MapDisplay.degrees(f.getLatE7()), MapDisplay.degrees(f.getLonE7()));
    }

    // ---- Text ----

    /** "Battery 80% · 3 minutes ago"; stale adds the clock time, offline adds "Offline". */
    private String snippet(LocationBook.Person p, boolean online, boolean stale, long now, ZoneId zone) {
        Mumble.RustpttHealth h = p.health();
        String battery = h != null && h.hasBatteryPct()
                ? getString(R.string.map_battery_pct, h.getBatteryPct())
                : getString(R.string.map_unknown);
        String age = ageText(p.lastFix().getTimeMs(), now, zone, stale);
        return getString(online ? R.string.map_snippet : R.string.map_snippet_offline, battery, age);
    }

    private String ageText(long timeMs, long now, ZoneId zone, boolean withClock) {
        PresenceRules.Age a = PresenceRules.age(timeMs, now, zone);
        int n = (int) a.value();
        String text = switch (a.unit()) {
            case JUST_NOW -> getString(R.string.map_age_just_now);
            case MINUTES -> getResources().getQuantityString(R.plurals.map_age_minutes, n, n);
            case HOURS -> getResources().getQuantityString(R.plurals.map_age_hours, n, n);
            case DATE -> a.at().format(DATE_TIME);
        };
        if (!withClock || a.unit() == PresenceRules.AgeUnit.DATE) return text;
        return getString(R.string.map_age_with_clock, text, a.at().format(CLOCK));
    }

    /** "12/19 14:32:05 (3 minutes ago)". */
    private String when(long timeMs, long now, ZoneId zone) {
        String time = LocalDateTime.ofInstant(Instant.ofEpochMilli(timeMs), zone).format(FULL_TIME);
        PresenceRules.Age a = PresenceRules.age(timeMs, now, zone);
        if (a.unit() == PresenceRules.AgeUnit.DATE) return time;
        return getString(R.string.map_age_with_clock, time, ageText(timeMs, now, zone, false));
    }

    private String sourceName(int source) {
        return switch (source) {
            case 0 -> getString(R.string.map_source_gps);
            case 1 -> getString(R.string.map_source_coarse);
            case PresenceRules.SOURCE_LAST_KNOWN -> getString(R.string.map_source_last_known);
            case 3 -> getString(R.string.map_source_wifi);
            default -> getString(R.string.map_unknown);
        };
    }

    private String millis(int ms) {
        return ms > 0 ? getString(R.string.map_detail_ms, ms) : getString(R.string.map_unknown);
    }

    private void line(StringBuilder sb, int label, String value) {
        sb.append(getString(R.string.map_detail_line, getString(label), value)).append('\n');
    }

    // ---- Dialogs and button ----

    private void showDetails(LocationBook.Person p) {
        if (p == null || p.lastFix() == null) return;
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        StringBuilder sb = new StringBuilder();
        line(sb, R.string.map_detail_status,
                getString(PresenceRules.isOnline(p, now) ? R.string.map_online : R.string.map_offline));
        Mumble.RustpttHealth h = p.health();
        if (h == null) {
            sb.append(getString(R.string.map_detail_no_health)).append('\n');
        } else {
            line(sb, R.string.map_detail_battery, h.hasBatteryPct()
                    ? getString(R.string.map_battery_pct, h.getBatteryPct()) : getString(R.string.map_unknown));
            line(sb, R.string.map_detail_charging, h.hasCharging()
                    ? getString(h.getCharging() ? R.string.map_yes : R.string.map_no) : getString(R.string.map_unknown));
            line(sb, R.string.map_detail_transport, h.hasUsingUdp()
                    ? (h.getUsingUdp() ? "UDP" : "TCP") : getString(R.string.map_unknown));
            line(sb, R.string.map_detail_rtt,
                    getString(R.string.map_detail_rtt_value, millis(h.getTcpRttMs()), millis(h.getUdpRttMs())));
            line(sb, R.string.map_detail_heartbeat, h.getHeartbeatS() > 0
                    ? getString(R.string.map_detail_seconds, h.getHeartbeatS()) : getString(R.string.map_unknown));
        }
        line(sb, R.string.map_detail_last_seen,
                p.lastSeenMs() > 0 ? when(p.lastSeenMs(), now, zone) : getString(R.string.map_unknown));
        Mumble.RustpttFix f = p.lastFix();
        line(sb, R.string.map_detail_fix_time, when(f.getTimeMs(), now, zone));
        line(sb, R.string.map_detail_source, sourceName(f.getSource()));
        line(sb, R.string.map_detail_accuracy, f.getAccDm() > 0
                ? getString(R.string.map_detail_meters, Math.round(MapDisplay.accuracyMeters(f)))
                : getString(R.string.map_unknown));
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(p.name())
                .setMessage(sb.toString().trim())
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void showTrackChooser() {
        List<String> names = new ArrayList<>();
        for (LocationBook.Person p : MapState.get().book().people()) {
            if (p.lastFix() != null) names.add(p.name());
        }
        if (names.isEmpty()) {
            Toast.makeText(requireContext(), R.string.map_tracks_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = names.toArray(new String[0]);
        boolean[] checked = new boolean[items.length];
        for (int i = 0; i < items.length; i++) {
            checked[i] = !hiddenTracks.contains(items[i]);
        }
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.map_tracks_title)
                .setMultiChoiceItems(items, checked, (dialog, which, isChecked) -> {
                    if (isChecked) {
                        hiddenTracks.remove(items[which]);
                    } else {
                        hiddenTracks.add(items[which]);
                    }
                    render(false);
                })
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void onLocateNow() {
        boolean sent = MapState.get().subscription().locateNow();
        Toast.makeText(requireContext(),
                sent ? R.string.map_locate_now_sent : R.string.map_locate_now_failed,
                Toast.LENGTH_SHORT).show();
        updateLocateButton();
    }

    private void updateLocateButton() {
        if (locateButton == null) return;
        LocationSubscription s = MapState.get().subscription();
        int seconds = MapDisplay.cooldownSeconds(s.cooldownRemainingMs());
        locateButton.setText(seconds > 0
                ? getString(R.string.map_locate_now_cooldown, seconds)
                : getString(R.string.map_locate_now));
        locateButton.setEnabled(seconds == 0 && s.isConnected());
    }

    // ---- Icons ----

    /** A coloured dot with the name and the snippet underneath; anchored at the dot's centre. */
    private MarkerIcon markerIcon(String name, String detail, int color) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float dp = dm.density;
        float radius = 7 * dp;
        float ring = 2 * dp;
        float gap = 2 * dp;
        float halo = 3 * dp;

        Paint namePaint = textPaint(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13, dm), 0xFF212121, true);
        Paint detailPaint = textPaint(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11, dm), 0xFF424242, false);
        Paint.FontMetrics nameMetrics = namePaint.getFontMetrics();
        Paint.FontMetrics detailMetrics = detailPaint.getFontMetrics();

        float dotSize = 2 * (radius + ring);
        float textWidth = Math.max(namePaint.measureText(name), detailPaint.measureText(detail)) + 2 * halo;
        int width = (int) Math.ceil(Math.max(dotSize, textWidth));
        int height = (int) Math.ceil(dotSize + gap
                + (nameMetrics.descent - nameMetrics.ascent)
                + (detailMetrics.descent - detailMetrics.ascent) + halo);

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        float cx = width / 2f;
        float cy = radius + ring;
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor(Color.WHITE);
        canvas.drawCircle(cx, cy, radius + ring, dot);
        dot.setColor(color);
        canvas.drawCircle(cx, cy, radius, dot);

        float y = dotSize + gap - nameMetrics.ascent;
        drawHaloText(canvas, name, cx, y, namePaint, halo);
        y += nameMetrics.descent - detailMetrics.ascent;
        drawHaloText(canvas, detail, cx, y, detailPaint, halo);

        return new MarkerIcon(new BitmapDrawable(getResources(), bitmap), cy / height);
    }

    private static Paint textPaint(float size, int color, boolean bold) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(size);
        p.setColor(color);
        p.setTextAlign(Paint.Align.CENTER);
        if (bold) p.setTypeface(Typeface.DEFAULT_BOLD);
        return p;
    }

    private static void drawHaloText(Canvas canvas, String text, float x, float y, Paint fill, float halo) {
        Paint outline = new Paint(fill);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(halo);
        outline.setStrokeJoin(Paint.Join.ROUND);
        outline.setColor(Color.WHITE);
        canvas.drawText(text, x, y, outline);
        canvas.drawText(text, x, y, fill);
    }

    /** The local "I am here" dot: shown only on this phone, never uploaded. */
    private Bitmap blueDot() {
        float dp = getResources().getDisplayMetrics().density;
        float radius = 7 * dp;
        float ring = 3 * dp;
        int size = (int) Math.ceil(2 * (radius + ring));
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        canvas.drawCircle(size / 2f, size / 2f, radius + ring, p);
        p.setColor(0xFF1A73E8);
        canvas.drawCircle(size / 2f, size / 2f, radius, p);
        return bitmap;
    }
}

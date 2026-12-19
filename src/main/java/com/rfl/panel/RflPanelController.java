package com.rfl.panel;

import ws.yume.toolkit.clipboard.Clipboard;
import ws.yume.toolkit.text.PlayerNames;
import com.rfl.RflConfig;
import com.rfl.log.CollisionLog;
import com.rfl.log.PluginHistory;
import com.rfl.log.PluginEntry;
import com.rfl.log.PluginLog;
import com.rfl.log.PluginSnapshotter;
import com.rfl.log.SealedHistory;
import com.rfl.overlay.EventTileOverlay;
import com.rfl.overlay.TeamTileOverlay;
import com.rfl.replay.ClipStatus;
import com.rfl.replay.ReplayRecorder;
import com.rfl.replay.ReplayState;
import com.rfl.replay.ReplayStatus;
import com.rfl.teams.Teams;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.swing.SwingUtilities;

import com.google.gson.Gson;

import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.Player;
import net.runelite.api.WorldView;
import net.runelite.client.RuneLite;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;

/**
 * The RFL sidebar panel behind "Show RFL panel": adds and removes it, builds a {@link PanelModel}
 * on the client thread at most every {@link #REFRESH_MS} (sooner when an event arrives) and hands
 * it to the EDT only when it changed, and runs the Copy plugin history, Clear, Save last (a replay
 * buffer clip, also on the Save replay clip hotkey) and Copy folder path buttons.
 *
 * <p>Threads: {@link #syncPanel}, {@link #removePanel} and the button handlers on the EDT;
 * {@link #refresh} on the client thread; file IO on the injected executor.
 */
@Slf4j
@Singleton
public final class RflPanelController
{
    static final long REFRESH_MS = 500;
    /** Where the RFL button sits in the sidebar; RuneLite orders buttons by this, lowest first. */
    private static final int NAVIGATION_PRIORITY = 10;
    /** While a replay is saving, so its progress bar moves. */
    static final long SAVING_REFRESH_MS = 200;

    private final RflConfig config;
    private final ClientToolbar clientToolbar;
    private final SessionEvents session;
    private final PluginLog pluginLog;
    private final CollisionLog collisionLog;
    private final ReplayRecorder replayRecorder;
    private final ScheduledExecutorService executor;
    private final ConfigManager configManager;
    private final Gson gson;
    private final Teams teams;
    private final Client client;
    private final TeamTileOverlay teamTiles;
    private final EventTileOverlay eventTiles;
    private final ClientThread clientThread;
    private final PluginSnapshotter snapshotter;

    // EDT only.
    private RflPanel panel;
    private NavigationButton button;

    // Client thread only.
    private long refreshAt;
    private long seenSessionVersion = -1;
    private long seenTeamsVersion = -1;
    private boolean seenInPoh;
    private boolean seenRecording;
    private boolean seenArmed;
    private ReplayState seenReplayState = ReplayState.IDLE;
    private PanelModel lastModel;
    private PanelModel.ClipView lastClip;
    private ClipStatus.State seenClipState = ClipStatus.State.IDLE;
    /** A short notice on the clip line (the hotkey while not recording), and until when; client thread. */
    private String clipNotice;
    private long clipNoticeUntil;
    /**
     * Set from any thread (a new panel on the EDT, a team change) so the next refresh sends a model
     * unconditionally. Read and cleared in one step, so a set racing the refresh is never lost.
     */
    private final AtomicBoolean resend = new AtomicBoolean();

    @Inject
    RflPanelController(RflConfig config, ClientToolbar clientToolbar, SessionEvents session,
        PluginLog pluginLog, CollisionLog collisionLog, ReplayRecorder replayRecorder,
        ScheduledExecutorService executor, ConfigManager configManager, Gson gson, Teams teams, Client client,
        TeamTileOverlay teamTiles, EventTileOverlay eventTiles, ClientThread clientThread,
        PluginSnapshotter snapshotter)
    {
        this.snapshotter = snapshotter;
        this.clientThread = clientThread;
        this.eventTiles = eventTiles;
        this.teamTiles = teamTiles;
        this.teams = teams;
        this.client = client;
        this.gson = gson;
        this.collisionLog = collisionLog;
        this.configManager = configManager;
        this.config = config;
        this.clientToolbar = clientToolbar;
        this.session = session;
        this.pluginLog = pluginLog;
        this.replayRecorder = replayRecorder;
        this.executor = executor;
    }

    private static final DateTimeFormatter HISTORY_FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss");

    /** {@code RUNELITE_DIR/rfl}, the folder Copy folder path copies. */
    static Path rflDir()
    {
        return RuneLite.RUNELITE_DIR.toPath().resolve("rfl");
    }

    /** {@code RUNELITE_DIR/rfl/history}, where a copy too long for one Discord message is saved. */
    static Path historyDir()
    {
        return rflDir().resolve("history");
    }

    /** {@code RUNELITE_DIR/rfl/replays/snapshot reviews}, where clips are saved. */
    static Path clipDir()
    {
        return rflDir().resolve("replays").resolve("snapshot reviews");
    }

    /** EDT: adds or removes the RFL panel to match the setting. */
    public void syncPanel()
    {
        if (!config.showPanel())
        {
            removePanel();
            return;
        }
        if (button != null)
        {
            return;
        }
        panel = new RflPanel(this::copyFolderPath, this::copyPluginHistory, this::toggleRecording, this::clearCollisions,
            this::clearIncompletes, teams::assign, teams::clear);
        panel.setTeamsShowing(teamTiles::setShowing);
        panel.setEventTile(eventTiles::select);
        panel.setSaveClip(this::saveClip);
        panel.setCopyClipFolderPath(this::copyClipFolderPath);
        button = NavigationButton.builder()
            .tooltip("RFL")
            .icon(RflPanel.icon())
            .priority(NAVIGATION_PRIORITY)
            .panel(panel)
            .build();
        clientToolbar.addNavigation(button);
        // A new panel starts empty: make the next client-thread refresh send a model.
        invalidate();
    }

    /** EDT. */
    public void removePanel()
    {
        if (button != null)
        {
            clientToolbar.removeNavigation(button);
        }
        button = null;
        panel = null;
        teamTiles.setShowing(false);
        eventTiles.select(null);
    }

    /** Any thread: the next {@link #refresh} rebuilds and re-sends the model. */
    public void invalidate()
    {
        resend.set(true);
    }

    /**
     * Client thread, every ClientTick: rebuilds the model when something it shows changed, or at
     * most every {@link #REFRESH_MS} for the rest ({@link #SAVING_REFRESH_MS} while a replay is
     * saving), and sends it to the EDT only when it differs. Runs whether or not a file is open, so
     * a save finishing on the writer's thread after the recorder stopped keeps showing.
     */
    public void refresh(boolean inPoh)
    {
        if (!config.showPanel())
        {
            return;
        }
        long now = System.currentTimeMillis();
        long sessionVersion = session.version();
        boolean recording = replayRecorder.recording();
        boolean armed = config.recordReplays();
        // The cheap state first: the full status is only built once the throttle lets a refresh through.
        ReplayState replayState = replayRecorder.state();
        boolean force = resend.getAndSet(false);
        long teamsVersion = teams.version();
        ClipStatus clip = replayRecorder.clipStatus();
        boolean changed = force || sessionVersion != seenSessionVersion || teamsVersion != seenTeamsVersion
            || inPoh != seenInPoh || recording != seenRecording || armed != seenArmed
            || replayState != seenReplayState || clip.getState() != seenClipState;
        long every = replayState == ReplayState.SAVING || clip.getState() == ClipStatus.State.SAVING
            ? SAVING_REFRESH_MS : REFRESH_MS;
        if (!changed && now - refreshAt < every)
        {
            return;
        }
        ReplayStatus replay = replayRecorder.status(now);
        seenReplayState = replay.getState();
        boolean buttonChanged = force || armed != seenArmed || recording != seenRecording;
        refreshAt = now;
        seenSessionVersion = sessionVersion;
        seenTeamsVersion = teamsVersion;
        seenInPoh = inPoh;
        seenRecording = recording;
        if (buttonChanged)
        {
            SwingUtilities.invokeLater(() ->
            {
                if (panel != null)
                {
                    panel.setRecording(armed, recording);
                }
            });
        }
        seenArmed = armed;
        seenClipState = clip.getState();
        sendClip(force, clip, armed, recording, now);

        PanelModel model = PanelModel.of(inPoh, recording, session.collisionCount(), session.incompleteCount(),
            session.collisions(), session.incompletes(), session.latest(), PanelModel.replayStrip(replay, armed, now),
            PanelModel.savedTick(collisionLog.lastSavedAtMs(), pluginLog.lastSavedAtMs(), now),
            PanelModel.teams(inPoh ? playersHere() : List.of(), teams.assigned(), config.reportContacts()),
            session::stamp, ZoneId.systemDefault());
        if (!force && model.equals(lastModel))
        {
            return;
        }
        lastModel = model;
        SwingUtilities.invokeLater(() ->
        {
            if (panel != null)
            {
                panel.update(model);
            }
        });
    }

    /** Client thread: the Save last button and clip line, sent to the EDT only when they changed. */
    private void sendClip(boolean force, ClipStatus clip, boolean armed, boolean recording, long now)
    {
        if (clipNotice != null && now >= clipNoticeUntil)
        {
            clipNotice = null;
        }
        PanelModel.ClipView view = PanelModel.clipView(clip, armed, recording, ReplayRecorder.clipSeconds(config),
            clipNotice, now);
        if (!force && view.equals(lastClip))
        {
            return;
        }
        lastClip = view;
        SwingUtilities.invokeLater(() ->
        {
            if (panel != null)
            {
                panel.setClip(view);
            }
        });
    }

    /**
     * Any thread (the Save last button on the EDT, the hotkey on the EDT): saves a clip of the open
     * recording on the client thread, where the recorder's state lives. Not recording, it puts a
     * short notice on the clip line instead.
     */
    public void saveClip()
    {
        clientThread.invoke(() ->
        {
            long now = System.currentTimeMillis();
            if (!replayRecorder.saveClip(now))
            {
                clipNotice = PanelModel.CLIP_NOT_RECORDING;
                clipNoticeUntil = now + PanelModel.CLIP_NOTICE_SHOW_MS;
            }
            else
            {
                clipNotice = null;
            }
            invalidate();
        });
    }

    /** EDT: copies the clips folder's path (creating the folder first, so the path leads somewhere). */
    private void copyClipFolderPath()
    {
        copyPath(clipDir(), PanelModel.CLIPS_PATH_COPIED);
    }

    /**
     * EDT: flips the Record replays setting. The recorder opens or closes the file on its next
     * ClientTick (closing saves it), and the next refresh relabels the button.
     */
    private void toggleRecording()
    {
        configManager.setConfiguration(RflConfig.GROUP, "recordReplays", !config.recordReplays());
        invalidate();
    }

    /** Client thread: sanitized names of the players in the scene, the local player included. */
    private List<String> playersHere()
    {
        List<String> names = new ArrayList<>();
        WorldView view = client.getTopLevelWorldView();
        if (view == null)
        {
            return names;
        }
        for (Player p : view.players())
        {
            String name = PlayerNames.sanitized(p);
            if (name != null)
            {
                names.add(name);
            }
        }
        return names;
    }

    /** EDT, after the panel's inline confirmation: clears this session's collisions (never the files). */
    private void clearCollisions()
    {
        session.clearCollisions();
        invalidate();
    }

    /** EDT, after the panel's inline confirmation: clears this session's incompletes (never the files). */
    private void clearIncompletes()
    {
        session.clearIncompletes();
        invalidate();
    }

    /** EDT: copies {@code RUNELITE_DIR/rfl}'s path (creating the folder first, so the path leads somewhere). */
    private void copyFolderPath()
    {
        copyPath(rflDir(), PanelModel.FOLDER_PATH_COPIED);
    }

    /**
     * EDT: creates {@code dir} off the EDT, then puts its absolute path on the clipboard and says so
     * beside Copy plugin history. Plugins may not open folders (that runs the system file manager),
     * so the player pastes the path into theirs.
     */
    private void copyPath(Path dir, String copied)
    {
        executor.execute(() ->
        {
            try
            {
                Files.createDirectories(dir);
            }
            catch (IOException e)
            {
                log.warn("RFL: can't create {}", dir, e);
            }
            String path = dir.toAbsolutePath().toString();
            SwingUtilities.invokeLater(() ->
            {
                if (panel != null)
                {
                    panel.showCopyResult(Clipboard.copy(path) ? copied : PanelModel.CLIPBOARD_BUSY);
                }
            });
        });
    }

    /**
     * EDT: reads today's plugin file and lays it out for Discord ({@link PluginHistory}) off the EDT,
     * then copies the text on the EDT and says what was copied.
     */
    private void copyPluginHistory()
    {
        String key = config.historyPublicKey();
        if (key != null && !key.trim().isEmpty())
        {
            copyEncryptedHistory(key);
            return;
        }
        long now = System.currentTimeMillis();
        executor.execute(() ->
        {
            String raw;
            try
            {
                raw = pluginLog.readToday(now);
            }
            catch (IOException e)
            {
                log.warn("RFL: can't read today's plugin file", e);
                showCopyResult(PanelModel.COPY_FAILED);
                return;
            }
            PluginHistory.Result history = raw == null ? null
                : PluginHistory.format(gson, Arrays.asList(raw.split("\r?\n")), ZoneId.systemDefault(),
                    PluginHistory.DISCORD_LIMIT);
            String text = history == null ? null : history.getText();
            SwingUtilities.invokeLater(() ->
            {
                String message = text == null ? PanelModel.NO_HISTORY : PluginHistory.copiedMessage(history);
                if (text != null && !Clipboard.copy(text))
                {
                    message = PanelModel.CLIPBOARD_BUSY;
                }
                if (panel != null)
                {
                    panel.showCopyResult(message);
                }
            });
        });
    }

    /**
     * EDT: the encrypted copy ({@link SealedHistory}), from memory only, never the day files a
     * player can edit: this session's lines and the plugin list right now. Player, world and
     * plugins are read on the client thread; compression and sealing (well under a millisecond)
     * run on the executor; the clipboard on the EDT. An invalid key copies nothing.
     */
    private void copyEncryptedHistory(String key)
    {
        clientThread.invoke(() ->
        {
            long now = System.currentTimeMillis();
            String rsn = PlayerNames.sanitized(client.getLocalPlayer());
            int world = client.getWorld();
            List<PluginEntry> live = snapshotter.snapshot();
            executor.execute(() ->
            {
                SealedHistory.Copy copy = SealedHistory.copy(gson, key, pluginLog.sessionLines(), live, rsn, world,
                    now, ZoneId.systemDefault());
                Path file = null;
                if (copy.isAsFile())
                {
                    try
                    {
                        file = saveHistoryFile(historyDir(), copy.getText(), now);
                    }
                    catch (IOException e)
                    {
                        log.warn("RFL: can't save the plugin history file", e);
                        showCopyResult(PanelModel.HISTORY_FILE_FAILED);
                        return;
                    }
                }
                Path saved = file;
                SwingUtilities.invokeLater(() ->
                {
                    String message = copy.getMessage();
                    boolean copied = copy.getText() == null
                        || (saved != null ? FileClipboard.copy(saved.toFile()) : Clipboard.copy(copy.getText()));
                    if (!copied)
                    {
                        message = PanelModel.CLIPBOARD_BUSY;
                    }
                    if (panel != null)
                    {
                        panel.showCopyResult(message);
                    }
                });
            });
        });
    }

    /**
     * Executor: writes {@code text} to {@code dir/rfl-history_<date>_<time>.txt} (local time),
     * creating the folder; a second copy in the same second replaces the first.
     */
    static Path saveHistoryFile(Path dir, String text, long nowMs) throws IOException
    {
        Files.createDirectories(dir);
        String stamp = HISTORY_FILE_TIME.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()));
        return Files.write(dir.resolve("rfl-history_" + stamp + ".txt"), text.getBytes(StandardCharsets.UTF_8));
    }

    private void showCopyResult(String message)
    {
        SwingUtilities.invokeLater(() ->
        {
            if (panel != null)
            {
                panel.showCopyResult(message);
            }
        });
    }
}

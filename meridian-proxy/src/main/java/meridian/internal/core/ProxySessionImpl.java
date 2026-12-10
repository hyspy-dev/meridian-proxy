package meridian.internal.core;

import meridian.api.packet.Packet;
import meridian.api.session.ProxySession;
import meridian.api.session.SessionPhase;
import meridian.internal.HytaleAuthState;
import meridian.internal.Version;
import meridian.protocol.PacketRegistry;
import meridian.protocol.io.PacketIO;
import meridian.protocol.io.PacketStatsRecorder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Per-stream-pair context shared by C2S and S2C handlers.
 *
 * <p>Implements the module-facing {@link ProxySession} interface and adds the
 * proxy-internal plumbing (channel wiring, auth state, typed packet sends,
 * phase advancement) that modules must not see.
 */
public class ProxySessionImpl implements ProxySession {
    private static final Logger log = LoggerFactory.getLogger(ProxySessionImpl.class);

    private final HytaleAuthState authState;
    private volatile Channel clientChannel;
    private volatile Channel serverChannel;
    private volatile SessionPhase phase = SessionPhase.PRE_AUTH;
    private final Map<Class<?>, Object> attachments = new ConcurrentHashMap<>();
    /** Set when no game is behind this session - the proxy plays the client (headless). */
    private volatile meridian.api.session.HeadlessClient headless;

    public ProxySessionImpl(HytaleAuthState authState) {
        this.authState = authState;
    }

    public void setClientChannel(Channel ch) { this.clientChannel = ch; }
    public void setServerChannel(Channel ch) { this.serverChannel = ch; }
    public HytaleAuthState authState() { return authState; }
    public void setHeadless(meridian.api.session.HeadlessClient client) { this.headless = client; }

    @Override
    public meridian.api.session.HeadlessClient headless() { return headless; }
    public SessionPhase phase() { return phase; }

    /**
     * Advance the session phase. Only moves forward — out-of-order or repeated
     * triggers (e.g. AUTH_COMPLETE arriving after WORLD_LOADED) are ignored.
     * Returns true if the phase actually changed.
     */
    public boolean advancePhase(SessionPhase next) {
        if (next.ordinal() > phase.ordinal()) {
            phase = next;
            return true;
        }
        return false;
    }
    
    /** Internal access for pipeline assembly / emergency close. Normal handlers should not use these. */
    Channel clientChannelRaw() { return clientChannel; }
    Channel serverChannelRaw() { return serverChannel; }

    /**
     * Closes both channels asynchronously: the server's once what was written to it has gone out -
     * a last packet (the client's word that it is leaving) is not lost to the close - and the
     * client's after it. The client's end closed first takes the server's stream down with it (a
     * headless client's end does so at once), the write still queued for it then failing.
     *
     * <p>The server's QUIC stream is ended, not torn down: its sending side finished (FIN after the
     * data), and the server, reading to the end, closes the connection - as the game does when it
     * quits. A stream reset while the server is still sending drops what was still to go.
     */
    public void disconnect() {
        Channel server = serverChannel;
        Channel client = clientChannel;
        if (server == null || !server.isActive()) {
            close(client);
            return;
        }
        // Queued behind the writes already handed to the server's loop: its flush completes once they are out.
        server.eventLoop().execute(() -> server.writeAndFlush(io.netty.buffer.Unpooled.EMPTY_BUFFER).addListener(f -> {
            if (!f.isSuccess()) {
                log.warn("disconnect: what was written to the server did not all go out ({})", String.valueOf(f.cause()));
            }
            if (server instanceof io.netty.incubator.codec.quic.QuicStreamChannel stream && !stream.isOutputShutdown()) {
                stream.shutdownOutput().addListener(x -> close(client));
            } else {
                server.close();
                close(client);
            }
        }));
    }

    private static void close(Channel ch) {
        if (ch != null && ch.isActive()) {
            ch.eventLoop().execute(ch::close);
        }
    }

    public void flushS2CBuffering() {
        if (serverChannel != null && serverChannel.isActive()) {
            serverChannel.eventLoop().execute(() -> {
                serverChannel.pipeline().fireUserEventTriggered(new PacketForwarder.FlushBufferingEvent());
            });
        }
    }

    /** Pre-framed [len|id|payload] write to client. */
    public void sendRawToClient(ByteBuf framed) {
        if (headless != null) {
            // No game to show it to; the packet was made and seen (tapped), and ends here.
            if (framed.refCnt() > 0) framed.release();
            return;
        }
        Channel ch = clientChannel;
        if (ch == null || !ch.isActive()) {
            log.warn("sendRawToClient failed — client channel not available");
            if (framed.refCnt() > 0) framed.release();
            return;
        }
        ch.eventLoop().execute(() -> ch.writeAndFlush(framed));
    }

    /** Pre-framed [len|id|payload] write to server. */
    public void sendRawToServer(ByteBuf framed) {
        Channel ch = serverChannel;
        if (ch == null || !ch.isActive()) {
            log.warn("sendRawToServer failed — server channel not available");
            if (framed.refCnt() > 0) framed.release();
            return;
        }
        ch.eventLoop().execute(() -> ch.writeAndFlush(framed).addListener(f -> {
            if (!f.isSuccess()) {
                log.warn("sendRawToServer: the write did not go out ({})", f.cause() == null ? "?" : f.cause().toString());
            }
        }));
    }

    @SuppressWarnings("unchecked")
    public <T> T getAttachment(Class<T> type) {
        return (T) attachments.get(type);
    }

    public <T> void setAttachment(Class<T> type, T value) {
        attachments.put(type, value);
    }

    // ------------------------------------------------------------------
    // High-level send (api) — frames + compresses, bypasses the handler chain
    // ------------------------------------------------------------------

    @Override
    public void sendToClient(Packet packet) {
        ByteBuf framed = frame(packet, false);
        if (framed != null) {
            sendRawToClient(framed);
            tapForged(packet, meridian.api.packet.Direction.S2C);
        }
    }

    @Override
    public java.util.concurrent.CompletableFuture<Void> writeToClient(Packet packet) {
        java.util.concurrent.CompletableFuture<Void> done = new java.util.concurrent.CompletableFuture<>();
        ByteBuf framed = frame(packet, false);
        if (framed == null) {
            done.complete(null);
            return done;
        }
        tapForged(packet, meridian.api.packet.Direction.S2C);
        Channel ch = clientChannel;
        if (headless != null || ch == null || !ch.isActive()) {
            sendRawToClient(framed);    // releases it, and says why where that is worth saying
            done.complete(null);
            return done;
        }
        ch.eventLoop().execute(() -> ch.writeAndFlush(framed).addListener(f -> {
            if (f.isSuccess()) {
                done.complete(null);
            } else {
                done.completeExceptionally(f.cause() == null
                        ? new java.io.IOException("the write to the client did not go out") : f.cause());
            }
        }));
        return done;
    }

    @Override
    public void sendToServer(Packet packet) {
        ByteBuf framed = frame(packet, true);
        if (framed != null) {
            sendRawToServer(framed);
            tapForged(packet, meridian.api.packet.Direction.C2S);
        }
    }

    /** Lets the control channel see a packet the proxy made itself, not one it passed on. */
    private void tapForged(Packet packet, meridian.api.packet.Direction direction) {
        if (packet instanceof meridian.protocol.Packet p) {
            Integer id = PacketRegistry.getId(p.getClass());
            meridian.internal.control.PacketTap.offer(this, direction, id == null ? -1 : id, p,
                    meridian.internal.control.PacketTap.Outcome.FORGED);
        }
    }

    /**
     * Serialises a packet into a fresh framed buffer, or null on failure. The
     * {@code toServer} direction picks the matching registry table — a C2S
     * packet ({@code ClientMovement}, {@code DropItemStack}) lives only in the
     * to-server table, so framing it through the to-client table would NPE.
     */
    private ByteBuf frame(Packet packet, boolean toServer) {
        if (!(packet instanceof meridian.protocol.Packet p)) {
            log.warn("sendTo*: {} is not a protocol packet — ignored", packet);
            return null;
        }
        Integer id = PacketRegistry.getId(p.getClass());
        PacketRegistry.PacketInfo info = id == null ? null
                : (toServer ? PacketRegistry.getToServerPacketById(id)
                            : PacketRegistry.getToClientPacketById(id));
        if (info == null) {
            log.error("sendTo*: {} is not registered as a {} packet — cannot serialise",
                    p.getClass().getSimpleName(), toServer ? "C2S" : "S2C");
            return null;
        }
        ByteBuf out = Unpooled.buffer();
        try {
            PacketIO.writeFramedPacketWithInfo(p, info, out, out.alloc(), PacketStatsRecorder.NOOP);
            return out;
        } catch (Exception e) {
            log.error("sendTo*: failed to serialise {}: {}", p.getClass().getSimpleName(), e.toString());
            out.release();
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Request/response over the S2C stream
    // ------------------------------------------------------------------

    private static final class PendingAwait {
        final Class<?> type;
        final Predicate<Object> matcher;
        final CompletableFuture<Object> future;

        PendingAwait(Class<?> type, Predicate<Object> matcher, CompletableFuture<Object> future) {
            this.type = type;
            this.matcher = matcher;
            this.future = future;
        }
    }

    private final List<PendingAwait> pendingAwaits = new CopyOnWriteArrayList<>();

    @Override
    public <R extends Packet> CompletableFuture<R> sendAndAwait(
            Packet request, Class<R> responseType, Predicate<R> matcher, Duration timeout) {
        CompletableFuture<R> future = new CompletableFuture<>();
        @SuppressWarnings("unchecked")
        PendingAwait pending = new PendingAwait(
                responseType,
                (Predicate<Object>) (Predicate<?>) matcher,
                (CompletableFuture<Object>) (CompletableFuture<?>) future);
        pendingAwaits.add(pending);
        future.whenComplete((r, e) -> pendingAwaits.remove(pending));
        future.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
        sendToServer(request);
        return future;
    }

    /**
     * Offers an observed S2C packet to outstanding {@link #sendAndAwait} calls.
     * Invoked by the router on the server-to-client path.
     */
    public void tryCompleteAwaits(Packet packet) {
        if (pendingAwaits.isEmpty()) return;
        for (PendingAwait pending : pendingAwaits) {
            if (!pending.type.isInstance(packet)) continue;
            try {
                if (pending.matcher.test(packet)) {
                    pending.future.complete(packet);
                }
            } catch (Exception e) {
                log.error("sendAndAwait matcher threw: {}", e.toString());
            }
        }
    }

    // ------------------------------------------------------------------
    // Protocol-staleness signal
    // ------------------------------------------------------------------

    private static final int STALE_DESER_THRESHOLD = 25;
    private final AtomicInteger deserFailures = new AtomicInteger();
    private volatile boolean staleWarned = false;

    /**
     * Records a failed deserialization of a <em>known</em> packet. A burst of
     * these is the real evidence that meridian-protocol is out of date for this
     * Hytale build — unlike a CRC mismatch, which changes on every harmless
     * update. Warns once, when the count crosses the threshold.
     */
    public void recordDeserFailure() {
        int n = deserFailures.incrementAndGet();
        if (n == STALE_DESER_THRESHOLD && !staleWarned) {
            staleWarned = true;
            log.warn("{} known packets failed to parse this session — meridian-protocol is "
                            + "likely out of date for this Hytale build. Update the proxy: {}",
                    n, Version.RELEASES_URL);
        }
    }
}

package cloide.server.websocket;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.security.AuthenticatedUser;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 管理单 JVM 内存中的一次性 Monitor ticket，避免浏览器把长期 JWT 放入 WebSocket URL。
 *
 * <p>多实例化阶段一（2026-08-17）：Redis 关闭时（默认）注册本内存实现；
 * Redis 启用时由 {@link RedisMonitorTicketServiceImpl} 取代（互斥条件）。</p>
 */
@Service
@ConditionalOnProperty(name = "cloide.redis.enabled", havingValue = "false", matchIfMissing = true)
public class MonitorTicketServiceImpl implements MonitorTicketService {

    private static final Duration DEFAULT_TICKET_TTL = Duration.ofSeconds(30);
    private static final int TICKET_BYTES = 32;
    static final int MAX_PENDING_TICKETS = 4096;
    private final SecureRandom secureRandom = new SecureRandom();
    private final ConcurrentMap<String, TicketEntry> tickets = new ConcurrentHashMap<>();
    private final AtomicInteger pendingTicketCount = new AtomicInteger();
    private final Duration ticketTtl;
    private final Clock clock;
    private final int maxPendingTickets;

    /** Spring 组件扫描使用统一 UTC Clock，ticket 有效期 30 秒。 */
    // 多构造器场景下明确指定生产注入入口，避免 Spring 尝试寻找无参构造器。
    @Autowired
    public MonitorTicketServiceImpl(Clock clock) {
        this(DEFAULT_TICKET_TTL, clock, MAX_PENDING_TICKETS);
    }

    /** 包私有构造，允许测试注入 TTL 和可控 Clock。 */
    MonitorTicketServiceImpl(Duration ticketTtl, Clock clock) {
        this(ticketTtl, clock, MAX_PENDING_TICKETS);
    }

    /** 包私有构造，允许测试注入小容量，生产仍固定使用默认上限。 */
    MonitorTicketServiceImpl(Duration ticketTtl, Clock clock, int maxPendingTickets) {
        if (maxPendingTickets <= 0) {
            throw new IllegalArgumentException("maxPendingTickets must be positive");
        }
        this.ticketTtl = ticketTtl;
        this.clock = clock;
        this.maxPendingTickets = maxPendingTickets;
    }

    /** 为已认证用户签发一次性 ticket。 */
    public MonitorTicketVo issue(AuthenticatedUser user) {
        while (true) {
            byte[] bytes = new byte[TICKET_BYTES];
            secureRandom.nextBytes(bytes);
            String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            Instant expiresAt = Instant.now(clock).plus(ticketTtl);
            reserveTicketSlot();
            if (tickets.putIfAbsent(ticket, new TicketEntry(user, expiresAt)) == null) {
                return new MonitorTicketVo(ticket, expiresAt.atOffset(ZoneOffset.UTC));
            }
            // 256 位随机值碰撞虽不可实际触发，仍释放预占槽位并重试，避免覆盖未消费票据。
            pendingTicketCount.decrementAndGet();
        }
    }

    /**
     * 用 CAS 预占全局槽位，避免散列到不同 bin 的并发签发同时越过容量硬上限。
     * 快路径不加全局锁；只有达到上限才执行过期清理。
     */
    private void reserveTicketSlot() {
        while (true) {
            int currentCount = pendingTicketCount.get();
            if (currentCount >= maxPendingTickets) {
                purgeExpiredTickets();
                currentCount = pendingTicketCount.get();
                if (currentCount >= maxPendingTickets) {
                    throw new BusinessException(ErrorCode.MONITOR_TICKET_LIMIT_REACHED);
                }
            }
            if (pendingTicketCount.compareAndSet(currentCount, currentCount + 1)) {
                return;
            }
        }
    }

    /** 原子消费 ticket，过期或重复使用均视为未认证。 */
    public AuthenticatedUser consume(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        TicketEntry entry = tickets.remove(ticket);
        if (entry == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        pendingTicketCount.decrementAndGet();
        if (!entry.expiresAt().isAfter(Instant.now(clock))) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return entry.user();
    }

    /** 每分钟清理已过期但从未被消费的 ticket，防止内存无界累积。 */
    @Scheduled(fixedDelay = 60_000)
    public void purgeExpiredTickets() {
        Instant now = Instant.now(clock);
        tickets.forEach((ticket, entry) -> {
            if (!entry.expiresAt().isAfter(now) && tickets.remove(ticket, entry)) {
                pendingTicketCount.decrementAndGet();
            }
        });
    }

    private record TicketEntry(AuthenticatedUser user, Instant expiresAt) {
    }
}

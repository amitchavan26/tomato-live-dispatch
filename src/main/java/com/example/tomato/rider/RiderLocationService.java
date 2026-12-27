package com.example.tomato.rider;

import com.example.tomato.auth.AuthenticatedUser;
import com.example.tomato.auth.SecurityUtils;
import com.example.tomato.common.ForbiddenException;
import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.common.ServiceUnavailableException;
import com.example.tomato.order.UserRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class RiderLocationService {

    public static final String GEO_KEY = "riders:locations";
    public static final String LAST_SEEN_KEY = "riders:last_seen";
    public static final long ONLINE_TTL_MS = 60_000L;

    private static final DefaultRedisScript<Long> UPSERT_LOCATION_SCRIPT = new DefaultRedisScript<>(
            """
            local prev = redis.call('ZSCORE', KEYS[2], ARGV[3])
            if prev and tonumber(prev) > tonumber(ARGV[4]) then
                return 0
            end
            redis.call('GEOADD', KEYS[1], ARGV[1], ARGV[2], ARGV[3])
            redis.call('ZADD', KEYS[2], ARGV[4], ARGV[3])
            return 1
            """,
            Long.class
    );

    private static final DefaultRedisScript<Long> REMOVE_STALE_SCRIPT = new DefaultRedisScript<>(
            """
            local maxScore = tonumber(ARGV[1])
            local batchSize = tonumber(ARGV[2])
            local candidates = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', maxScore, 'LIMIT', 0, batchSize)
            local removed = 0
            for _, member in ipairs(candidates) do
                local current = redis.call('ZSCORE', KEYS[2], member)
                if current and tonumber(current) <= maxScore then
                    redis.call('ZREM', KEYS[2], member)
                    redis.call('ZREM', KEYS[1], member)
                    removed = removed + 1
                end
            end
            return removed
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final RiderRepository riderRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final double defaultSearchRadiusKm;
    private volatile Clock clock;

    @Autowired
    public RiderLocationService(
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            ApplicationEventPublisher eventPublisher,
            @Value("${dispatch.search-radius-km:5.0}") double defaultSearchRadiusKm) {
        this.redisTemplate = redisTemplate;
        this.riderRepository = riderRepository;
        this.eventPublisher = eventPublisher;
        this.defaultSearchRadiusKm = defaultSearchRadiusKm;
        this.clock = Clock.systemUTC();
    }

    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public RiderLocationResponse updateLocation(UUID riderId, UpdateLocationRequest request) {
        AuthenticatedUser actor = SecurityUtils.currentUser();
        if (actor.role() != UserRole.RIDER) {
            throw new ForbiddenException("Only riders can update rider locations");
        }

        if (!Double.isFinite(request.lat()) || !Double.isFinite(request.lng())) {
            throw new IllegalArgumentException("Coordinates must be finite numbers");
        }

        UUID ownerUserId = riderRepository.findOwnerUserIdByRiderId(riderId)
                .orElseThrow(() -> new ResourceNotFoundException("Rider not found"));
        if (!ownerUserId.equals(actor.userId())) {
            throw new ForbiddenException("Cannot update location for another rider");
        }

        long nowMs = clock.millis();
        try {
            redisTemplate.execute(
                    UPSERT_LOCATION_SCRIPT,
                    List.of(GEO_KEY, LAST_SEEN_KEY),
                    String.valueOf(request.lng()),
                    String.valueOf(request.lat()),
                    riderId.toString(),
                    String.valueOf(nowMs)
            );
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }

        eventPublisher.publishEvent(new RiderLocationUpdatedEvent(
                riderId, request.lat(), request.lng(), true, java.time.Instant.ofEpochMilli(nowMs)));

        return new RiderLocationResponse(riderId, request.lat(), request.lng(), true, nowMs);
    }

    public Optional<RiderLocationResponse> getLatestLocation(UUID riderId) {
        try {
            List<Point> positions = redisTemplate.opsForGeo().position(GEO_KEY, riderId.toString());
            if (positions == null || positions.isEmpty() || positions.get(0) == null) {
                return Optional.empty();
            }
            Point p = positions.get(0);
            Double lastSeen = redisTemplate.opsForZSet().score(LAST_SEEN_KEY, riderId.toString());
            long updatedAt = lastSeen != null ? lastSeen.longValue() : 0L;
            boolean online = lastSeen != null && (clock.millis() - lastSeen.longValue()) < ONLINE_TTL_MS;
            return Optional.of(new RiderLocationResponse(riderId, p.getY(), p.getX(), online, updatedAt));
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }
    }

    public boolean isOnline(UUID riderId) {
        try {
            Double lastSeen = redisTemplate.opsForZSet().score(LAST_SEEN_KEY, riderId.toString());
            if (lastSeen == null) {
                return false;
            }
            return (clock.millis() - lastSeen.longValue()) < ONLINE_TTL_MS;
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }
    }

    public Set<UUID> findOnlineRiderIds() {
        long minScore = clock.millis() - ONLINE_TTL_MS + 1;
        try {
            Set<String> members = redisTemplate.opsForZSet()
                    .rangeByScore(LAST_SEEN_KEY, minScore, Double.POSITIVE_INFINITY);
            if (members == null || members.isEmpty()) {
                return Collections.emptySet();
            }
            return members.stream().map(UUID::fromString).collect(Collectors.toSet());
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }
    }

    @Scheduled(fixedDelay = 10_000)
    public long removeStaleLocations() {
        return removeStaleLocations(100);
    }

    public long removeStaleLocations(int batchSize) {
        long maxStaleScore = clock.millis() - ONLINE_TTL_MS;
        try {
            Long removed = redisTemplate.execute(
                    REMOVE_STALE_SCRIPT,
                    List.of(GEO_KEY, LAST_SEEN_KEY),
                    String.valueOf(maxStaleScore),
                    String.valueOf(batchSize)
            );
            return removed != null ? removed : 0L;
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }
    }

    public List<RiderCandidate> findNearestEligibleRiders(double lat, double lng) {
        return findNearestEligibleRiders(lat, lng, defaultSearchRadiusKm);
    }

    public List<RiderCandidate> findNearestEligibleRiders(double lat, double lng, double radiusKm) {
        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults;
        try {
            geoResults = redisTemplate.opsForGeo().search(
                    GEO_KEY,
                    GeoReference.fromCoordinate(lng, lat),
                    new Distance(radiusKm, Metrics.KILOMETERS),
                    RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                            .includeDistance()
                            .includeCoordinates()
                            .sortAscending()
            );
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }

        if (geoResults == null || geoResults.getContent().isEmpty()) {
            return Collections.emptyList();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> content = geoResults.getContent();
        List<String> candidateMemberIds = new ArrayList<>(content.size());
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : content) {
            String member = r.getContent().getName();
            if (member != null && r.getContent().getPoint() != null) {
                candidateMemberIds.add(member);
            }
        }
        if (candidateMemberIds.isEmpty()) {
            return Collections.emptyList();
        }

        // Batched ZMSCORE lookup scoped strictly to nearby GEO candidates instead of scanning all online riders.
        List<Double> lastSeenScores;
        try {
            lastSeenScores = redisTemplate.opsForZSet()
                    .score(LAST_SEEN_KEY, candidateMemberIds.toArray(new Object[0]));
        } catch (DataAccessException ex) {
            throw new ServiceUnavailableException("Location service temporarily unavailable", ex);
        }
        if (lastSeenScores == null || lastSeenScores.isEmpty()) {
            return Collections.emptyList();
        }

        long nowMs = clock.millis();
        record GeoHit(UUID riderId, double lat, double lng, double distanceKm) {}
        List<GeoHit> onlineHits = new ArrayList<>();
        int scoreIdx = 0;
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : content) {
            String member = r.getContent().getName();
            Point point = r.getContent().getPoint();
            if (member == null || point == null) {
                continue;
            }
            Double lastSeen = scoreIdx < lastSeenScores.size() ? lastSeenScores.get(scoreIdx) : null;
            scoreIdx++;
            if (lastSeen != null && (nowMs - lastSeen.longValue()) < ONLINE_TTL_MS) {
                onlineHits.add(new GeoHit(
                        UUID.fromString(member), point.getY(), point.getX(), r.getDistance().getValue()));
            }
        }

        if (onlineHits.isEmpty()) {
            return Collections.emptyList();
        }

        List<UUID> candidateIds = onlineHits.stream().map(GeoHit::riderId).toList();
        Map<UUID, Rider> availableById = riderRepository.findAvailableByIds(candidateIds).stream()
                .collect(Collectors.toMap(Rider::getId, Function.identity()));

        List<RiderCandidate> candidates = new ArrayList<>();
        for (GeoHit hit : onlineHits) {
            Rider rider = availableById.get(hit.riderId());
            if (rider != null) {
                candidates.add(new RiderCandidate(
                        rider.getId(),
                        hit.lat(),
                        hit.lng(),
                        hit.distanceKm(),
                        rider.getCapacity(),
                        rider.getActiveOrders()
                ));
            }
        }
        return candidates;
    }
}

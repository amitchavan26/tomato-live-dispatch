package com.example.tomato.rider;

import com.example.tomato.auth.User;
import jakarta.persistence.*;
import jakarta.validation.constraints.Min;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false, unique = true)
    private User user;

    @Min(1)
    @Column(name = "capacity", nullable = false)
    private Integer capacity = 2;

    @Min(0)
    @Column(name = "active_orders", nullable = false)
    private Integer activeOrders = 0;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected Rider() {}

    public Rider(User user) {
        this.user = user;
    }

    public Rider(User user, Integer capacity) {
        this.user = user;
        this.capacity = capacity;
    }

    public UUID getId() {
        return id;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public Integer getCapacity() {
        return capacity;
    }

    public void setCapacity(Integer capacity) {
        this.capacity = capacity;
    }

    public Integer getActiveOrders() {
        return activeOrders;
    }

    public void setActiveOrders(Integer activeOrders) {
        this.activeOrders = activeOrders;
    }

    public boolean hasFreeCapacity() {
        return activeOrders < capacity;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    @PrePersist
    protected void onCreate() {
        this.createdAt = OffsetDateTime.now();
        this.updatedAt = OffsetDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = OffsetDateTime.now();
    }
}
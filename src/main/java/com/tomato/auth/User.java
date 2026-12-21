package com.tomato.auth;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "users")
public class User {

    /**
     * Sentinel stored for eval-created actors. It never matches a BCrypt hash,
     * so we avoid slow BCrypt hashing when creating hundreds of test actors.
     */
    public static final String NO_PASSWORD_LOGIN = "!NO_PASSWORD_LOGIN!";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(nullable = false, unique = true, length = 180)
    private String email;

    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Role role;

    @Column
    private Integer capacity;

    @Column
    private Double lat;

    @Column
    private Double lng;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected User() {
    }

    public User(String name, String email, String passwordHash, Role role, Integer capacity, Double lat, Double lng) {
        this.name = name;
        this.email = email;
        this.passwordHash = passwordHash;
        this.role = role;
        this.capacity = capacity;
        this.lat = lat;
        this.lng = lng;
        this.createdAt = Instant.now();
    }

    @PrePersist
    void prePersist() {
        if (this.createdAt == null) {
            this.createdAt = Instant.now();
        }
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Role getRole() {
        return role;
    }

    public Integer getCapacity() {
        return capacity;
    }

    public Double getLat() {
        return lat;
    }

    public Double getLng() {
        return lng;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}

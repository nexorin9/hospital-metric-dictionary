package com.hospital.metricdict.caliber;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 口径实体。caliber_code 是权威主键，version 是该编码下的版本号，
 * 二者构成唯一键。caliber_text 为口径原文（院内登记的统计口径定义），
 * effective_from / effective_to 构成生效期间。
 *
 * 不可变对象 + Builder：口径制品入库后不允许静默改写，
 * 变更一律产生新版本（旧版本置 已废止 归档）。
 */
public final class Caliber {

    private final String caliberCode;
    private final int version;
    private final String caliberName;
    private final String parentCode;
    private final String caliberText;
    private final LocalDate effectiveFrom;
    private final LocalDate effectiveTo;
    private final Integer prevVersion;
    private final CaliberStatus status;
    private final List<String> declaredDownstream;
    private final Instant updatedAt;

    private Caliber(Builder b) {
        this.caliberCode = b.caliberCode;
        this.version = b.version;
        this.caliberName = b.caliberName;
        this.parentCode = b.parentCode;
        this.caliberText = b.caliberText;
        this.effectiveFrom = b.effectiveFrom;
        this.effectiveTo = b.effectiveTo;
        this.prevVersion = b.prevVersion;
        this.status = b.status;
        this.declaredDownstream = List.copyOf(b.declaredDownstream);
        this.updatedAt = b.updatedAt;
    }

    public String caliberCode() {
        return caliberCode;
    }

    public int version() {
        return version;
    }

    public String caliberName() {
        return caliberName;
    }

    public String parentCode() {
        return parentCode;
    }

    public String caliberText() {
        return caliberText;
    }

    public LocalDate effectiveFrom() {
        return effectiveFrom;
    }

    public LocalDate effectiveTo() {
        return effectiveTo;
    }

    public Integer prevVersion() {
        return prevVersion;
    }

    public CaliberStatus status() {
        return status;
    }

    public List<String> declaredDownstream() {
        return Collections.unmodifiableList(new ArrayList<>(declaredDownstream));
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public boolean isArchived() {
        return status != null && status.isArchived();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String caliberCode;
        private int version;
        private String caliberName;
        private String parentCode;
        private String caliberText;
        private LocalDate effectiveFrom;
        private LocalDate effectiveTo;
        private Integer prevVersion;
        private CaliberStatus status;
        private List<String> declaredDownstream = new ArrayList<>();
        private Instant updatedAt;

        public Builder caliberCode(String v) {
            this.caliberCode = v;
            return this;
        }

        public Builder version(int v) {
            this.version = v;
            return this;
        }

        public Builder caliberName(String v) {
            this.caliberName = v;
            return this;
        }

        public Builder parentCode(String v) {
            this.parentCode = v;
            return this;
        }

        public Builder caliberText(String v) {
            this.caliberText = v;
            return this;
        }

        public Builder effectiveFrom(LocalDate v) {
            this.effectiveFrom = v;
            return this;
        }

        public Builder effectiveTo(LocalDate v) {
            this.effectiveTo = v;
            return this;
        }

        public Builder prevVersion(Integer v) {
            this.prevVersion = v;
            return this;
        }

        public Builder status(CaliberStatus v) {
            this.status = v;
            return this;
        }

        public Builder declaredDownstream(List<String> v) {
            this.declaredDownstream = v == null ? new ArrayList<>() : new ArrayList<>(v);
            return this;
        }

        public Builder updatedAt(Instant v) {
            this.updatedAt = v;
            return this;
        }

        public Caliber build() {
            return new Caliber(this);
        }
    }
}
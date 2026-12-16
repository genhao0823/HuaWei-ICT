package cloide.server.module.ai.model;

/** 健康报告窗口内指标均值与峰值投影；窗口无采样时 MySQL 聚合值为 null。 */
public class MetricAggregates {

    private Double avgCpuPercent;
    private Double maxCpuPercent;
    private Double avgMemoryPercent;
    private Double maxMemoryPercent;
    private Double avgDiskPercent;
    private Double maxDiskPercent;

    public Double getAvgCpuPercent() { return avgCpuPercent; }
    public void setAvgCpuPercent(Double value) { avgCpuPercent = value; }

    public Double getMaxCpuPercent() { return maxCpuPercent; }
    public void setMaxCpuPercent(Double value) { maxCpuPercent = value; }

    public Double getAvgMemoryPercent() { return avgMemoryPercent; }
    public void setAvgMemoryPercent(Double value) { avgMemoryPercent = value; }

    public Double getMaxMemoryPercent() { return maxMemoryPercent; }
    public void setMaxMemoryPercent(Double value) { maxMemoryPercent = value; }

    public Double getAvgDiskPercent() { return avgDiskPercent; }
    public void setAvgDiskPercent(Double value) { avgDiskPercent = value; }

    public Double getMaxDiskPercent() { return maxDiskPercent; }
    public void setMaxDiskPercent(Double value) { maxDiskPercent = value; }
}

package eu.wohlben.qits.system.contracts;

import eu.wohlben.qits.system.targets.control.TargetsConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A {@link TargetsConfig} outside CDI, for a commissioner pointed at a pact's mock idp. */
record SuiteTargetsConfig(String idpUrl, String clientId, String secret) implements TargetsConfig {

  @Override
  public Map<String, String> tenants() {
    return Map.of();
  }

  @Override
  public String environment() {
    return "dev";
  }

  @Override
  public Map<String, String> slotImages() {
    return Map.of();
  }

  @Override
  public Optional<String> probeImage() {
    return Optional.empty();
  }

  @Override
  public Optional<String> nodeMirrorImage() {
    return Optional.empty();
  }

  @Override
  public Optional<String> domain() {
    return Optional.empty();
  }

  @Override
  public Optional<String> networkAccessUrl() {
    return Optional.empty();
  }

  @Override
  public String publicUrl() {
    return "wss://system.qits.invalid";
  }

  @Override
  public RegistryMirrors registryMirrors() {
    return new RegistryMirrors() {
      @Override
      public Optional<List<String>> registryHosts() {
        return Optional.empty();
      }

      @Override
      public Optional<List<String>> mirrorHosts() {
        return Optional.empty();
      }

      @Override
      public Optional<List<String>> upstreams() {
        return Optional.empty();
      }
    };
  }

  @Override
  public Release release() {
    return new Release() {
      @Override
      public String checkoutMemory() {
        return "1g";
      }

      @Override
      public String idleMemory() {
        return "128m";
      }

      @Override
      public java.time.Duration provisionGrace() {
        return java.time.Duration.ofMinutes(10);
      }

      @Override
      public java.time.Duration keepGrace() {
        return java.time.Duration.ofSeconds(60);
      }

      @Override
      public int preparerConcurrency() {
        return 4;
      }

      @Override
      public int imageBuildMemory() {
        return 4000;
      }

      @Override
      public int coresPerBuild() {
        return 4;
      }

      @Override
      public int estimateRequests() {
        return 20;
      }

      @Override
      public int estimatePercentile() {
        return 75;
      }

      @Override
      public java.time.Duration preparerCheck() {
        return java.time.Duration.ofSeconds(30);
      }
    };
  }

  @Override
  public LoginIssues loginIssues() {
    return new LoginIssues() {
      @Override
      public boolean enabled() {
        return false;
      }

      @Override
      public List<String> harnesses() {
        return List.of("claude");
      }

      @Override
      public String project() {
        return "qits";
      }

      @Override
      public Duration sweep() {
        return Duration.ofMinutes(5);
      }

      @Override
      public Duration confirm() {
        return Duration.ofMinutes(10);
      }

      @Override
      public String projectsUrl() {
        return "";
      }

      @Override
      public String egressUrl() {
        return "";
      }
    };
  }

  @Override
  public Docker docker() {
    return new Docker() {
      @Override
      public Duration timeout() {
        return Duration.ofSeconds(30);
      }

      @Override
      public Duration execGrace() {
        return Duration.ofSeconds(10);
      }

      @Override
      public Duration diskUsageTimeout() {
        return Duration.ofSeconds(135);
      }
    };
  }

  @Override
  public Optional<String> runnerVersionOverride() {
    return Optional.empty();
  }

  @Override
  public Duration reconnectGrace() {
    return Duration.ofMinutes(2);
  }

  @Override
  public Duration offlineGrace() {
    return Duration.ofMinutes(3);
  }

  @Override
  public String offlineCheckInterval() {
    return "30s";
  }

  @Override
  public Duration silenceLimit() {
    return Duration.ofMinutes(1);
  }

  @Override
  public String silenceCheckInterval() {
    return "15s";
  }

  @Override
  public String commissionReconcileInterval() {
    return "1h";
  }

  @Override
  public Duration estateInterval() {
    return Duration.ofMinutes(1);
  }

  @Override
  public String nodeMemoryReserve() {
    return "2g";
  }

  @Override
  public Healthcheck healthcheck() {
    return new Healthcheck() {
      @Override
      public List<Duration> schedule() {
        return List.of();
      }

      @Override
      public Duration timeout() {
        return Duration.ofMinutes(5);
      }

      @Override
      public String sweepInterval() {
        return "1m";
      }

      @Override
      public Starts starts() {
        return () -> Duration.ofMinutes(30);
      }
    };
  }

  @Override
  public Dialback dialback() {
    return new Dialback() {
      @Override
      public int threshold() {
        return 3;
      }

      @Override
      public Duration cooloff() {
        return Duration.ofMinutes(30);
      }
    };
  }

  @Override
  public Idp idp() {
    return new Idp() {
      @Override
      public String url() {
        return idpUrl;
      }

      @Override
      public Optional<String> clientId() {
        return Optional.of(clientId);
      }

      @Override
      public Optional<String> clientSecret() {
        return Optional.of(secret);
      }

      @Override
      public Duration patience() {
        return Duration.ZERO;
      }

      @Override
      public Duration requestTimeout() {
        return Duration.ofSeconds(5);
      }
    };
  }
}

package com.sanhua.marketingcost.service.vacuum;

import java.util.Set;

/** 通知技术补录按型号重新核对未分派的用电缺项。 */
public record PlateVacuumModelsChanged(Set<String> models) {
  public PlateVacuumModelsChanged {
    models = Set.copyOf(models);
  }
}

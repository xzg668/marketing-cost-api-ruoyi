package com.sanhua.marketingcost.integration.oa.directory;

import java.util.List;
import java.util.function.BiConsumer;

public interface OaPersonDirectoryGateway {
  OaOrganizationTree organizations();
  OaDirectorySnapshot load(OaOrganizationTree tree, List<String> extra, boolean includeDefaults,
      BiConsumer<Integer, Integer> progress);

  default OaDirectorySnapshot load() {
    return load(organizations(), List.of(), true, (done, total) -> {});
  }
}

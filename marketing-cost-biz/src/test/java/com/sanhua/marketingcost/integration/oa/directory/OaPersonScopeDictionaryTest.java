package com.sanhua.marketingcost.integration.oa.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.controller.SysDictDataController;
import com.sanhua.marketingcost.dto.system.SysDictDataRequest;
import com.sanhua.marketingcost.entity.system.SysDictData;
import com.sanhua.marketingcost.entity.system.SysDictType;
import com.sanhua.marketingcost.mapper.SysDictDataMapper;
import com.sanhua.marketingcost.mapper.SysDictTypeMapper;
import com.sanhua.marketingcost.service.impl.SysDictDataServiceImpl;
import com.sanhua.marketingcost.service.impl.SysDictTypeServiceImpl;
import org.junit.jupiter.api.Test;

class OaPersonScopeDictionaryTest {
  @Test
  void genericDictionaryCannotReadChangeOrDeleteScope() {
    var types = mock(SysDictTypeMapper.class);
    var data = mock(SysDictDataMapper.class);
    var typeService = new SysDictTypeServiceImpl(types, data);
    var dataService = new SysDictDataServiceImpl(data);
    var controller = new SysDictDataController(data, dataService);
    var type = new SysDictType();
    type.setDictType(OaPersonScopeRepository.DICT_TYPE);
    var item = new SysDictData();
    item.setDictType(type.getDictType());
    var normal = new SysDictData();
    normal.setDictType("normal");
    when(types.selectById(1L)).thenReturn(type);
    when(data.selectById(2L)).thenReturn(item);
    when(data.selectById(3L)).thenReturn(normal);
    assertThat(typeService.getById(1L)).isNull();
    assertThat(dataService.getById(2L)).isNull();
    assertThat(dataService.getById(3L)).isSameAs(normal);
    assertThat(typeService.isDictTypeUnique("OA_PERSON_SYNC_SCOPE", null)).isFalse();
    var request = new SysDictDataRequest();
    request.setDictType("oa_person_sync_scope ");
    assertThat(controller.create(request).isSuccess()).isFalse();
    assertThat(controller.update(3L, request).isSuccess()).isFalse();
    assertThat(controller.delete(2L).isSuccess()).isFalse();
  }
}

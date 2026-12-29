package com.onthegomap.planetiler.examples;

import static org.junit.jupiter.api.Assertions.*;

import com.onthegomap.planetiler.examples.BuildingGroups.*;
import java.util.*;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;

class BuildingGroupsTest {
  private static Face face(String key, String kind, double left, double right) {
    var tags=new HashMap<String,Object>();
    tags.put("isPart",kind!=null);
    if(kind!=null)tags.put("buildingPartType",kind);
    var shape=new GeometryFactory().toGeometry(new Envelope(left,right,0,10));
    return new Face(key,Long.parseLong(key.substring(1)),shape,tags);
  }

  private final Face shell=face("w1",null,0,10);
  private final Face part=face("w2","yes",0,5);
  private final Face upper=face("r2","yes",5,10);
  private final Map<String,Face> faces=Map.of("w1",shell,"w2",part,"r2",upper);
  private final List<Member> links=List.of(new Member("w1","outline"),new Member("w2","part"),new Member("r2","part"));

  @Test void relationKeepsDistinctMembersAndMaximumHeight(){
    part.tags().put("height",12d);
    upper.tags().put("height",31.5);
    var result=new BuildingGroups(faces,Map.of("r11",links));
    assertEquals(31.5,result.groups.get("r11").height());
    assertSame(result.owners.get("w2"),result.owners.get("r2"));
    assertEquals(2,result.groups.get("r11").parts().size());
    assertTrue(result.issues.isEmpty());
  }

  @Test void unresolvedRelationsDoNotFallBackToSpatialGuesses(){
    for(var input:List.of(Map.of("r11",links,"r12",links),
        Map.of("r11",List.of(links.get(0),links.get(1),new Member("r99","part"))),
        Map.of("r11",List.of(links.get(0),links.get(1),new Member("r2","outline"))))){
      var result=new BuildingGroups(faces,input);
      assertTrue(result.issues.containsKey("r11"));
      assertEquals("unresolved",result.owners.get("w2").source());
      assertEquals("w2",result.owners.get("w2").id());
    }
  }

  @Test void spatialFallbackRequiresUniqueShellAndCompleteCoverage(){
    assertEquals("containment",new BuildingGroups(faces,Map.of()).owners.get("w2").source());
    var duplicate=new HashMap<>(faces);
    duplicate.put("w7",face("w7",null,0,10));
    assertEquals("unresolved",new BuildingGroups(duplicate,Map.of()).owners.get("w2").source());
    assertEquals("unresolved",new BuildingGroups(Map.of("w1",shell,"w2",part),Map.of()).owners.get("w2").source());
    var roof=face("w2","roof",0,10);
    assertEquals("unresolved",new BuildingGroups(Map.of("w1",shell,"w2",roof),Map.of()).owners.get("w2").source());
  }

  @Test void diskBatchesKeepSpatialCandidatesAndSharedMembersTogether(@TempDir Path dir) throws Exception {
    try (var stage = new BuildingStage(dir)) {
      stage.put(part);
      stage.put(upper);
      stage.put(shell);
      stage.put(face("w7",null,15,20));
      stage.put(face("w8","yes",15,20));
      stage.put(face("w9",null,15,20));
      stage.relation("r25","West",List.of(new Member("w7","outline"),new Member("w8","part")));
      stage.relation("r26","East",List.of(new Member("w9","outline"),new Member("w8","part")));
      stage.put(face("w10",null,25,30));
      stage.put(face("w11","yes",35,40));
      var owners = new HashMap<String,Group>();
      var issues = new HashMap<String,String>();
      stage.resolve(1,groups -> {
        groups.owners.forEach((key,owner) -> assertNull(owners.put(key,owner)));
        issues.putAll(groups.issues);
      });
      assertEquals(8,owners.size());
      assertEquals("standalone",owners.get("w10").source());
      assertEquals("orphan",issues.get("w11"));
      assertEquals("unresolved",owners.get("w8").source());
      assertEquals("shared-member",issues.get("r26"));
      assertEquals("containment",owners.get("w1").source());
      assertEquals(2,owners.get("w1").parts().size());
      assertSame(owners.get("w2"),owners.get("r2"));
    }
  }
}

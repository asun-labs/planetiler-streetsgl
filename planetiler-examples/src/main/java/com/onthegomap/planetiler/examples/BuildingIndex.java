package com.onthegomap.planetiler.examples;

import com.google.gson.Gson;
import vector_tile.VectorTileProto;
import com.onthegomap.planetiler.examples.BuildingGroups.*;
import com.onthegomap.planetiler.geo.GeoUtils;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.io.WKBWriter;

final class BuildingIndex {
  private static final Gson JSON=new Gson();
  private BuildingIndex(){}
  static void write(Path file,BuildingStage stage,BuildingStage.Sink render)throws Exception{
    var wkb=new WKBWriter();
    try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+file);
      Statement sql=db.createStatement()){
      db.setAutoCommit(false);
      sql.execute("create table buildings(id text primary key,outline text,name text,source text,height real,parts integer,west real,south real,east real,north real)");
      sql.execute("create table faces(id text primary key,building text,role text,tags text,geometry blob)");
      sql.execute("create index by_building on faces(building)");
      sql.execute("create table members(relation text,member text,role text)");
      sql.execute("create index by_relation on members(relation)");
      sql.execute("create index by_member on members(member)");
      sql.execute("create table issues(id text primary key,reason text)");
      sql.execute("create table building_tiles(building text,x integer,y integer,primary key(building,x,y)) without rowid");
      sql.execute("create index by_tile on building_tiles(x,y)");
      sql.execute("create table metadata(name text primary key,value text)");
      try(var group=db.prepareStatement("insert into buildings values(?,?,?,?,?,?,?,?,?,?)");
        var face=db.prepareStatement("insert into faces values(?,?,?,?,?)");
        var member=db.prepareStatement("insert into members values(?,?,?)");
        var issue=db.prepareStatement("insert into issues values(?,?)")){
        stage.resolve(4096, resolved -> {
          for(var g:resolved.groups.values()){
            var bounds=new Envelope();
            for(var f:java.util.stream.Stream.concat(java.util.stream.Stream.of(g.outline()),g.parts().stream()).toList()){
              var lonLat=GeoUtils.worldToLatLonCoords(f.shape());
              bounds.expandToInclude(lonLat.getEnvelopeInternal());
              insert(face,f.key(),g.id(),f.part()?"part":"outline",JSON.toJson(f.tags()),wkb.write(lonLat));
            }
            insert(group,g.id(),g.outline().part()?null:g.outline().key(),g.name(),g.source(),g.height(),g.parts().size(),
              bounds.getMinX(),bounds.getMinY(),bounds.getMaxX(),bounds.getMaxY());
          }
          for(var r:resolved.relations.entrySet())for(var m:r.getValue())insert(member,r.getKey(),m.key(),m.role());
          for(var item:resolved.issues.entrySet())insert(issue,item.getKey(),item.getValue());
          render.accept(resolved);
        });
      }
      db.commit();
    }
  }
  // The full archive also contains roads, water and labels. Read the building
  // ID dictionary directly without unpacking geometries or unrelated feature tags.
  static Set<String> buildingIds(byte[] bytes) throws java.io.IOException {
    var ids = new HashSet<String>();
    for (var layer : VectorTileProto.Tile.parseFrom(bytes).getLayersList()) {
      if (!layer.getName().equals("buildings") && !layer.getName().equals("building_outlines")) continue;
      int key = layer.getKeysList().indexOf("buildingId");
      for (var f : layer.getFeaturesList()) {
        String id = null;
        for (int i = 0; i < f.getTagsCount(); i += 2) {
          if (f.getTags(i) == key) {
            id = layer.getValues(f.getTags(i + 1)).getStringValue();
            break;
          }
        }
        if (id == null || id.isBlank()) throw new IllegalStateException("Missing building ID");
        ids.add(id);
      }
    }
    return ids;
  }

  static void finalizeArchive(Path tiles,Path file)throws Exception{
    try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+file);
        Connection mb=DriverManager.getConnection("jdbc:sqlite:"+tiles);
        var st=mb.createStatement();var sql=db.createStatement();
        var add=db.prepareStatement("insert or ignore into building_tiles values(?,?,?)");
        var metadata=db.prepareStatement("insert into metadata values(?,?)")){
      db.setAutoCommit(false);
      int count=0;
      try(var rows=st.executeQuery("select tile_column,tile_row,tile_data from tiles where zoom_level=16")){
        while(rows.next()){
          var bytes=rows.getBytes(3);
          if(bytes==null || bytes.length==0)continue;
          if(bytes.length>=2 && bytes[0]==31 && bytes[1]==(byte)139){
            try(var gzip=new GZIPInputStream(new ByteArrayInputStream(bytes))){bytes=gzip.readAllBytes();}
          }
          var ids=buildingIds(bytes);
          for(String id:ids)insert(add,id,rows.getInt(1),65535-rows.getInt(2));
          if(!ids.isEmpty())count++;
        }
      }
      // The staging area includes two tiles of context for boundary relations.
      // Do not publish those off-map features as queryable buildings.
      sql.execute("delete from buildings where not exists (select 1 from building_tiles where building=buildings.id)");
      sql.execute("delete from faces where not exists (select 1 from buildings where id=faces.building)");
      sql.execute("delete from members where relation not in (select relation from members join faces on member=faces.id)");
      sql.execute("delete from issues where not exists (select 1 from faces where id=issues.id) "+
        "and not exists (select 1 from members where relation=issues.id)");
      var report=new TreeMap<String,Object>();
      try(var rs=sql.executeQuery("select source,count(*),sum(parts) from buildings group by source")){
        while(rs.next())report.put(rs.getString(1),Map.of("buildings",rs.getInt(2),"parts",rs.getInt(3)));
      }
      try(var rs=sql.executeQuery("select count(*) from issues")){rs.next();report.put("issues",rs.getInt(1));}
      var sha=MessageDigest.getInstance("SHA-256");
      try(var in=new java.security.DigestInputStream(Files.newInputStream(tiles),sha)){
        in.transferTo(java.io.OutputStream.nullOutputStream());
      }
      report.put("sha256",HexFormat.of().formatHex(sha.digest()));
      report.put("tiles",count);
      report.put("schema","buildings-v2");
      for(var item:report.entrySet())insert(metadata,item.getKey(),item.getValue() instanceof Map?JSON.toJson(item.getValue()):item.getValue().toString());
      db.commit();
      Files.writeString(tiles.resolveSibling(tiles.getFileName()+".json"),JSON.toJson(report));
      System.out.println(JSON.toJson(report));
    }
  }
  private static void insert(PreparedStatement s,Object... values)throws SQLException{
    for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);
    s.executeUpdate();
  }
}

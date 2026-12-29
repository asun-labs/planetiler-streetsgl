# 默认全图切片与建筑关系索引

`StreetsProfile` 常规切片默认生成 buildings-v2。道路、水系、绿地、地名和建筑写入同一份 MBTiles。建筑归组无需开关，也无需单独切片。公园和 POI 的专用标签导出仍只写标签。

## 运行

准备原始 OSM 和水面数据，按 [README](README.md) 打包。在工程根目录使用默认输入 `data/sources/planet.osm.pbf` 和默认输出 `data/data.mbtiles` 时，执行以下命令即可。

```powershell
$jar = (Get-ChildItem planetiler-dist/target/*-with-deps.jar).FullName
java -Xmx110g -cp $jar com.onthegomap.planetiler.examples.StreetsProfile
```

也可指定本地 PBF、裁切范围与输出文件。例如用泰国原始数据生成曼谷全图。

```powershell
java -Xmx6g -cp $jar com.onthegomap.planetiler.examples.StreetsProfile --osm-path=data/sources/thailand-251119.osm.pbf --bounds=100.32,13.49,100.95,13.965 --threads=4 --storage=ram --nodemap-type=sortedtable --tmpdir=data/bangkok-job --output=data/bangkok-full.mbtiles
```

全图入口沿用原有覆盖输出行为。用新文件名验证可避免替换旧数据。临时目录由 Planetiler 清理，每个任务应使用独立目录。源数据须涵盖完整关系及成员。默认最高层级 Z16，显式降低最高层级会排除 Z16 建筑。

## 同批产物

| 文件 | 用途 |
| --- | --- |
| `*.mbtiles` | 完整地图。Z16 的 `buildings` 提供渲染几何，`building_outlines` 提供查询轮廓，避免重复拉伸主体 |
| `*.mbtiles.sqlite` | 建筑、部件、成员关系、原始经纬度 WKB、实际 XYZ 瓦片位置和待复核记录 |
| `*.mbtiles.json` | buildings-v2 统计与 MBTiles 的 SHA-256。tiles 表示含建筑或轮廓的 Z16 瓦片数 |

部署时将完整 MBTiles 作为主数据源。需要服务端建筑查询时，同步使用该文件对应的索引并核对摘要。不要将含道路等其他图层的完整地图作为单独的建筑覆盖层再叠加到另一份地图。旧成品不会因更新 JAR 自动改变。

## 归组规则

- 优先采用 OSM `type=building` 中明确的单个 `outline` 和完整的 `part`。保留部件的 `osmType`、`osmId`、高度、材质和颜色。整栋共用 `buildingId`、`partCount`、`hasParts`、`associationSource` 和可用的整栋名称、高度。编号前缀 r、w 分别表示 relation、way。
- 未明确归属时仅考虑唯一完整包覆且无竞争的轮廓，部件并集至少覆盖 90%，排除仅由附属结构组成的组合。共享部件、缺件、冲突等保留在索引中供复核，不强行合并。
- 在裁切前通过磁盘暂存完整几何和关系。R 树筛选空间候选，同一关系及其竞争轮廓在同一批次判断。普通批次目标为 4096 个面，单个关联集合超过目标时保持完整。大范围生产应为暂存数据库、排序和最终索引预留磁盘空间。

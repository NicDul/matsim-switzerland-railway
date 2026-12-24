# Timetable year 2027, Thursday 17 December 2026. Copy this folder to make another scenario (see README.md).

# Swiss GTFS timetable, from https://opentransportdata.swiss/en/group/timetables-gtfs
GTFS=original_data/gtfs/gtfs_fp2027_20261215.zip
DAY=20261217

# Railway tracks and train routes from OpenStreetMap. prepare/extend_map.py adds lines beyond this map.
MAP=original_data/osm/rail_2027.osm.pbf

# Trains with a stop in this area are part of the timetable. The default is the whole country.
COUNTRY=original_data/shp/switzerland/switzerland.shp

# Cases to prepare: name, or name=area for the trains that cross an area. "name" alone keeps every train.
CASES=(switzerland olten=original_data/shp/olten/olten.shp)

# Reviewed corrections of the feed, or empty.
CORRECTIONS=$SCENARIO/timetable.csv
# Train length, top speed, acceleration and braking, by GTFS line, @operator, line name or category.
FLEET=$SCENARIO/rolling_stock.csv

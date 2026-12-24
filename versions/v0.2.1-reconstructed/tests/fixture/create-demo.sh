#!/usr/bin/env bash
set -e
dir="${1:-demo-service}"
mkdir -p "$dir"
cd "$dir"
git init
git config user.name Demo
git config user.email demo@example.invalid
cat > Mapper.xml <<'XML'
<mapper namespace="demo.UserMapper">
  <sql id="cols">u.id,u.name</sql>
  <select id="find">
    SELECT <include refid="cols"/> FROM users u JOIN dept d ON u.dept_id=d.id
    WHERE d.code=#{code}
    <if test="status != null"> AND u.status=#{status}</if>
  </select>
</mapper>
XML
git add Mapper.xml
git commit -m 'Oracle baseline'
python3 - <<'PY'
from pathlib import Path
p=Path('Mapper.xml');p.write_text(p.read_text().replace('u.name',"COALESCE(u.name,'') AS name"))
PY
git add Mapper.xml
git commit -m 'GaussDB migration'
git log --oneline

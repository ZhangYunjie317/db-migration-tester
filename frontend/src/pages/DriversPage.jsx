import React, { useRef, useState } from 'react';
import { uploadDriver } from '../api/client';
import { isBuiltinDriver } from '../utils/uiHelpers';
import Badge from '../components/Badge';

export default function DriversPage({
  drivers,
  busyKey,
  runAction,
  onRefresh,
  onDelete,
}) {
  const [driverClass, setDriverClass] = useState('');
  const fileRef = useRef(null);

  const handleUpload = () =>
    runAction('upload', async () => {
      const file = fileRef.current?.files?.[0];
      if (!file) {
        throw new Error('请选择驱动 JAR 文件');
      }
      await uploadDriver(file, driverClass.trim());
      if (fileRef.current) fileRef.current.value = '';
      setDriverClass('');
      await onRefresh();
    });

  return (
    <>
      <div className="card">
        <h2>上传 JDBC 驱动</h2>
        <div className="subtle">
          上传 JDBC 驱动 JAR 文件。可自动识别 SPI 驱动类，也可以手动填写。
        </div>
        <label htmlFor="driverFile">驱动 JAR</label>
        <input id="driverFile" ref={fileRef} type="file" accept=".jar" />
        <label htmlFor="driverClass">驱动类（可留空自动识别）</label>
        <input
          id="driverClass"
          type="text"
          value={driverClass}
          onChange={(e) => setDriverClass(e.target.value)}
        />
        <div style={{ marginTop: 12 }}>
          <button
            type="button"
            className="primary"
            disabled={busyKey === 'upload'}
            aria-busy={busyKey === 'upload' ? 'true' : undefined}
            onClick={handleUpload}
          >
            上传
          </button>
        </div>
      </div>

      <div className="card">
        <h2>已安装驱动</h2>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>文件</th>
                <th>驱动类</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {drivers.length ? (
                drivers.map((x) => {
                  const builtin = isBuiltinDriver(x);
                  const deleting = busyKey === `delete:drivers:${x.id}`;
                  return (
                    <tr key={x.id}>
                      <td>
                        <span>{x.name}</span>
                        {builtin ? (
                          <>
                            {' '}
                            <Badge text="内置" />
                          </>
                        ) : null}
                      </td>
                      <td className="mon-mono">{x.class}</td>
                      <td className="cell-actions">
                        <button
                          type="button"
                          className="quiet"
                          disabled={builtin || deleting}
                          aria-busy={deleting ? 'true' : undefined}
                          title={builtin ? '内置驱动不可删除' : undefined}
                          onClick={() => onDelete('drivers', x.id)}
                        >
                          删除
                        </button>
                      </td>
                    </tr>
                  );
                })
              ) : (
                <tr>
                  <td colSpan={3} className="muted">
                    暂无记录
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </div>
    </>
  );
}

import React, { useRef, useState } from 'react';
import { uploadDriver } from '../api/client';

export default function DriversPage({
  drivers,
  busyKey,
  runAction,
  onRefresh,
  onDelete,
}) {
  const [driverClass, setDriverClass] = useState('');
  const [trusted, setTrusted] = useState(false);
  const fileRef = useRef(null);

  const handleUpload = () =>
    runAction('upload', async () => {
      const file = fileRef.current?.files?.[0];
      if (!file || !trusted) {
        throw new Error('请选择并确认可信驱动');
      }
      await uploadDriver(file, driverClass.trim(), true);
      if (fileRef.current) fileRef.current.value = '';
      setDriverClass('');
      setTrusted(false);
      await onRefresh();
    });

  return (
    <>
      <div className="card">
        <h2>上传 JDBC 驱动</h2>
        <div className="subtle">
          仅加载行内批准的可信 JAR。可自动识别 SPI 驱动类，也可以手动填写。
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
        <label className="check">
          <input
            id="trusted"
            type="checkbox"
            checked={trusted}
            onChange={(e) => setTrusted(e.target.checked)}
          />
          确认此文件是可信 JDBC 驱动
        </label>
        <button
          type="button"
          className="primary"
          disabled={busyKey === 'upload'}
          onClick={handleUpload}
        >
          上传
        </button>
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
                drivers.map((x) => (
                  <tr key={x.id}>
                    <td>{x.name}</td>
                    <td>{x.class}</td>
                    <td>
                      <button
                        type="button"
                        className="quiet"
                        disabled={busyKey === `delete:drivers:${x.id}`}
                        onClick={() => onDelete('drivers', x.id)}
                      >
                        删除
                      </button>
                    </td>
                  </tr>
                ))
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

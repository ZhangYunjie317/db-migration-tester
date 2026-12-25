import React, { useState } from 'react';
import { Trash2, Upload } from 'lucide-react';
import { uploadDriver } from '../api/client';
import { isBuiltinDriver } from '../utils/uiHelpers';
import Badge from '../components/Badge';
import { Button, FileDropzone, FormField, Input } from '../components/ui';

export default function DriversPage({
  drivers,
  busyKey,
  runAction,
  onRefresh,
  onDelete,
}) {
  const [driverClass, setDriverClass] = useState('');
  const [selectedFile, setSelectedFile] = useState(null);
  const [dropzoneKey, setDropzoneKey] = useState(0);

  const uploading = busyKey === 'upload';
  const driverList = drivers || [];

  const handleUpload = () =>
    runAction('upload', async () => {
      if (!selectedFile) {
        throw new Error('请选择驱动 JAR 文件');
      }
      await uploadDriver(selectedFile, driverClass.trim());
      setSelectedFile(null);
      setDriverClass('');
      setDropzoneKey((k) => k + 1);
      await onRefresh();
    });

  return (
    <>
      <div className="card">
        <h2>上传 JDBC 驱动</h2>
        <div className="subtle">
          上传 JDBC 驱动 JAR 文件。可自动识别 SPI 驱动类，也可以手动填写。
        </div>

        <div className="space-y-3.5 max-w-2xl">
          <FormField label="驱动 JAR" htmlFor="driverFile" required>
            <FileDropzone
              key={dropzoneKey}
              id="driverFile"
              accept=".jar"
              file={selectedFile}
              onFileChange={setSelectedFile}
              disabled={uploading}
            />
          </FormField>

          <FormField
            label="驱动类（可留空自动识别）"
            htmlFor="driverClass"
            hint="若驱动包未声明标准 SPI 服务清单，可在此手动填写完整驱动类名。"
          >
            <Input
              id="driverClass"
              mono
              allowClear
              value={driverClass}
              onChange={(e) => setDriverClass(e.target.value)}
              placeholder="可留空自动识别，如 oracle.jdbc.OracleDriver"
              disabled={uploading}
            />
          </FormField>

          <div className="pt-1">
            <Button
              variant="primary"
              loading={uploading}
              onClick={handleUpload}
            >
              {!uploading ? <Upload className="h-3.5 w-3.5" /> : null}
              <span>上传</span>
            </Button>
          </div>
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
              {driverList.length ? (
                driverList.map((x) => {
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
                        <Button
                          variant={builtin ? 'outline' : 'danger-outline'}
                          size="xs"
                          disabled={builtin}
                          loading={deleting}
                          title={builtin ? '内置驱动不可删除' : undefined}
                          onClick={() => onDelete('drivers', x.id)}
                        >
                          {!deleting ? <Trash2 className="h-3.5 w-3.5" /> : null}
                          <span>删除</span>
                        </Button>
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

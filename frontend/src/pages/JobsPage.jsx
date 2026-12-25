import React, { useMemo, useState } from 'react';
import { isActiveTask } from '../utils/sqlHelpers';
import JobList from '../components/JobList';
import { Button, Segmented } from '../components/ui';

export default function JobsPage({
  tasks,
  busyKey,
  onLogs,
  onStop,
  onResume,
  onDelete,
  onResults,
  onShowBatch,
  onNavigate,
}) {
  const [filter, setFilter] = useState('all');
  const allTasks = tasks || [];

  const counts = useMemo(() => {
    let active = 0;
    let done = 0;
    for (const t of allTasks) {
      if (isActiveTask(t)) active += 1;
      else done += 1;
    }
    return { all: allTasks.length, active, done };
  }, [allTasks]);

  const filteredTasks = useMemo(() => {
    if (filter === 'active') return allTasks.filter(isActiveTask);
    if (filter === 'done') return allTasks.filter((t) => !isActiveTask(t));
    return allTasks;
  }, [allTasks, filter]);

  return (
    <>
      {allTasks.length > 0 ? (
        <div className="card">
          <div className="flex items-center justify-between gap-3 flex-wrap">
            <Segmented
              size="sm"
              value={filter}
              onChange={setFilter}
              options={[
                { value: 'all', label: `全部任务 (${counts.all})` },
                { value: 'active', label: `运行中 (${counts.active})` },
                { value: 'done', label: `已结束 (${counts.done})` },
              ]}
            />
            {filter !== 'all' && filteredTasks.length === 0 ? (
              <Button
                variant="outline"
                size="xs"
                onClick={() => setFilter('all')}
              >
                查看全部任务
              </Button>
            ) : null}
          </div>
        </div>
      ) : null}

      <JobList
        tasks={filteredTasks}
        busyKey={busyKey}
        onLogs={onLogs}
        onStop={onStop}
        onResume={onResume}
        onDelete={onDelete}
        onResults={onResults}
        onShowBatch={onShowBatch}
        onGoCases={() => onNavigate('cases')}
      />
    </>
  );
}

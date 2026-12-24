import React from 'react';
import JobList from '../components/JobList';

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
  return (
    <JobList
      tasks={tasks}
      busyKey={busyKey}
      onLogs={onLogs}
      onStop={onStop}
      onResume={onResume}
      onDelete={onDelete}
      onResults={onResults}
      onShowBatch={onShowBatch}
      onGoCases={() => onNavigate('cases')}
    />
  );
}

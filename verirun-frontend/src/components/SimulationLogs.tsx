import React, { useEffect, useRef } from 'react';

interface SimulationLogsProps {
  logs: string[];
}

const SimulationLogs: React.FC<SimulationLogsProps> = ({ logs }) => {
  const logsEndRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    logsEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [logs]);

  return (
    <div className="simulation-logs-container">
      {logs.length === 0 ? (
        <div className="no-logs"></div>
      ) : (
        <pre className="logs-content">
          {logs.join('\n')}
        </pre>
      )}
      <div ref={logsEndRef} />
    </div>
  );
};

export default SimulationLogs;
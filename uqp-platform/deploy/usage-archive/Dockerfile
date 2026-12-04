FROM apache/spark@sha256:45eb1b8261a89bc7692be05aa4664676856f1c886cecc7b97b4e10f635b45b3c

# build_image.py creates a context containing only the verified dependencies and job.
COPY --chmod=0444 jars/*.jar /opt/spark/jars/
# COPY creates the parent directories as well, so they must be traversable by UID 185.
COPY --chmod=0555 usage_archive.py usage_events.py jdbc_profile.py spark_task_profile.py stage_cpu.py spark-stage-cpu-history.sql /opt/uqp/usage-archive/
ENV PYTHONPATH=/opt/uqp/usage-archive

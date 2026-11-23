output "service_role_arn" {
  description = "EMR service role ARN."
  value       = aws_iam_role.service.arn
}

output "instance_role_arn" {
  description = "EMR EC2 instance role ARN."
  value       = aws_iam_role.instance.arn
}

output "instance_profile_arn" {
  description = "EMR EC2 instance profile ARN."
  value       = aws_iam_instance_profile.instance.arn
}

output "log_uri" {
  description = "EMR log URI."
  value       = local.log_uri
}

output "cluster_id" {
  description = "Long-running cluster ID (EMR_CLUSTER_ID for scripts/run-bounded-pipeline.sh), or null."
  value       = var.cluster_enabled ? aws_emr_cluster.this[0].id : null
}

output "security_group_ids" {
  description = "EMR managed security groups."
  value = {
    primary        = aws_security_group.primary.id
    core           = aws_security_group.core.id
    service_access = aws_security_group.service_access.id
  }
}

# RunJobFlow request (EMR API field names) for a transient, step-driven cluster. modules/workflow
# embeds it in the Step Functions definition. Same bounds as the long-running cluster.
output "run_job_flow_parameters" {
  description = "RunJobFlow parameters of the transient cluster (Name is set per execution)."
  value = {
    ReleaseLabel          = local.cluster.release_label
    Applications          = [for a in local.cluster.applications : { Name = a }]
    ServiceRole           = local.cluster.service_role
    JobFlowRole           = aws_iam_instance_profile.instance.name
    SecurityConfiguration = local.cluster.security_config
    LogUri                = local.log_uri
    VisibleToAllUsers     = true
    StepConcurrencyLevel  = 1
    AutoTerminationPolicy = { IdleTimeout = local.cluster.idle_timeout }
    Instances = {
      Ec2SubnetId                   = local.cluster.subnet_id
      EmrManagedMasterSecurityGroup = aws_security_group.primary.id
      EmrManagedSlaveSecurityGroup  = aws_security_group.core.id
      ServiceAccessSecurityGroup    = aws_security_group.service_access.id
      KeepJobFlowAliveWhenNoSteps   = true
      TerminationProtected          = false
      UnhealthyNodeReplacement      = true
      InstanceGroups = [
        {
          Name          = "primary"
          InstanceRole  = "MASTER"
          Market        = "ON_DEMAND"
          InstanceType  = local.cluster.instance_type
          InstanceCount = 1
          EbsConfiguration = {
            EbsBlockDeviceConfigs = [{ VolumeSpecification = { SizeInGB = local.cluster.ebs_size_gb, VolumeType = "gp3" }, VolumesPerInstance = 1 }]
          }
        },
        {
          Name          = "core"
          InstanceRole  = "CORE"
          Market        = "ON_DEMAND"
          InstanceType  = local.cluster.instance_type
          InstanceCount = local.cluster.core_count
          EbsConfiguration = {
            EbsBlockDeviceConfigs = [{ VolumeSpecification = { SizeInGB = local.cluster.ebs_size_gb, VolumeType = "gp3" }, VolumesPerInstance = 1 }]
          }
        },
      ]
    }
    ManagedScalingPolicy = {
      ComputeLimits = {
        UnitType                     = "Instances"
        MinimumCapacityUnits         = local.cluster.min_units
        MaximumCapacityUnits         = local.cluster.max_units
        MaximumOnDemandCapacityUnits = local.cluster.max_units
        MaximumCoreCapacityUnits     = local.cluster.max_core_units
      }
    }
    BootstrapActions = [{
      Name                  = "max-lifetime-halt"
      ScriptBootstrapAction = { Path = local.bootstrap_path, Args = [tostring(local.cluster.max_lifetime)] }
    }]
    Configurations = [
      {
        Classification = "spark-defaults"
        Properties = {
          "spark.dynamicAllocation.enabled"      = "true"
          "spark.dynamicAllocation.maxExecutors" = tostring(var.spark_max_executors)
          "spark.yarn.maxAppAttempts"            = "1"
        }
      },
    ]
  }
}

output "max_capacity_units" {
  description = "Managed scaling maximum in core and task units, primary excluded (EMR_MAX_INSTANCES must be >= this + 1)."
  value       = var.max_capacity_units
}

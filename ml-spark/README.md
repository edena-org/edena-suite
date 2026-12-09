# Edena Spark ML Library [![version](https://img.shields.io/badge/version-1.3.0-green.svg)](https://peterbanda.net) [![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)](https://www.apache.org/licenses/LICENSE-2.0)

This is an extension of Spark ML library (version *2.2.0*) providing:

* Integrated service with a configurable classification and regression execution, cross-validation, and pre-processing.
* Several handy transformers and evaluators.
* Extension of classification and regression for the temporal domain mainly by two kernels (can be combined): a sliding window (delay line) and a reservoir computing network with various topologies and activiation functions.
* Convenient customizable pipeline execution.
* Summary evaluation metrics 

#### Examples

Once you have the *edena-spark_ml* lib on your classpath you are ready to go. To conveniently launch Spark-ML based (command line) apps the  *SparkMLApp* class with automatically created/injected resources: SparkSession and SparkMLService, can be used. You can explore and run the following examples demonstrating the basic functionality (all data is public):

* [Simple classification](src/main/scala/examples/SimpleClassification.scala) - for Iris data set
* [Classification with a custom Spark confing](src/main/scala/examples/ClassificationWithCustomSparkConf.scala) - for Iris data set
* [Classification with cross-validation](src/main/scala/examples/ClassificationWithCrossValidation.scala) - for Iris data set
* [Simple regression](src/main/scala/examples/SimpleRegression.scala) - for Abalone data set

as well as example classifications and regressions for temporal problems:

* [Temporal classification with sliding window (delay line)](src/main/scala/examples/TemporalClassificationWithSlidingWindow.scala) - for EEG eye movement time series
* [Temporal classification with a reservoir kernel](src/main/scala/examples/TemporalClassificationWithReservoirKernel.scala)  - for EEG eye movement time series
* [Temporal regression with a sliding window (delay line)](src/main/scala/examples/TemporalRegressionWithSlidingWindow.scala) - for S&P time series
* [Temporal regression with a reservoir kernel](src/main/scala/examples/TemporalRegressionWithReservoirKernel.scala) - for S&P time series

and clustering:
* [Simple clustering](src/main/scala/examples/SimpleClustering.scala) - for Iris data set


Note that time-series classifications (and predictions) using convolutional neural networks and LSTMs are served by <a href="https://github.com/edena-org/edena-dl4j">Edena DL4J library</a>.

#### Installation

All you need is **Scala 2.13** (2.13.18 or later) and **Java 17 or later** (tested with 17, 21, 25 and 27). To pull the library add the following dependency to *build.sbt*

```
"org.edena" %% "edena-spark_ml" % "1.3.0"
```

or to *pom.xml* (if you use maven)

```
<dependency>
    <groupId>org.edena</groupId>
    <artifactId>edena-spark_ml_2.13</artifactId>
    <version>1.3.0</version>
</dependency>
```

See [Using Edena as a dependency](../README.md#using-edena-as-a-dependency) for the version schemes your build needs.

#### Acknowledgement

Development of this library in [its original form](https://github.com/in-cal/incal-spark_ml) has been significantly supported by a one-year MJFF Grant (2018-2019):
*Scalable Machine Learning And Reservoir Computing Platform for Analyzing Temporal Data Sets in the Context of Parkinson’s Disease and Biomedicine*

<a href="https://www.michaeljfox.org"><img src="https://peterbanda.net/mjff_logo.png" width="700"></a>

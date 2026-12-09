# Edena DL4J Library [![version](https://img.shields.io/badge/version-1.3.0-green.svg)](https://peterbanda.net) [![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)](https://www.apache.org/licenses/LICENSE-2.0)

This is a wrapper of [Deeplearning4J library](https://deeplearning4j.org) designed especially for time-series classification and prediction using (one-dimensional) convolutional neural networks and LSTMs.

#### Example(s)

* [Classification of walking (gait) time series](src/main/scala/examples/WalkingActivityClassificationWithCNN.scala) - classification of WISDM data set into 6 activities/categories (e.g., walking, standing, and jogging) using CNNs

#### Installation

All you need is **Scala 2.13** (2.13.18 or later) and **Java 17 or later** (tested with 17, 21, 25 and 27). To pull the library add the following dependency to *build.sbt*

```
"org.edena" %% "edena-dl4j" % "1.3.0"
```

or to *pom.xml* (if you use maven)

```
<dependency>
    <groupId>org.edena</groupId>
    <artifactId>edena-dl4j_2.13</artifactId>
    <version>1.3.0</version>
</dependency>
```

See [Using Edena as a dependency](../README.md#using-edena-as-a-dependency) for the version schemes your build needs.

#### Acknowledgement

Development of this library in [its original form](https://github.com/in-cal/incal-dl4j) has been significantly supported by a one-year MJFF Grant (2018-2019):
*Scalable Machine Learning And Reservoir Computing Platform for Analyzing Temporal Data Sets in the Context of Parkinson’s Disease and Biomedicine*

<a href="https://www.michaeljfox.org"><img src="https://peterbanda.net/mjff_logo.png" width="700"></a>

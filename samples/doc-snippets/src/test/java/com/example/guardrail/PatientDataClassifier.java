package com.example.guardrail;

import akka.javasdk.agent.Classification;
import akka.javasdk.agent.Classifier;

/** Labels a text with a patient name as identity, and a text with a diagnosis as diagnosis. */
public class PatientDataClassifier implements Classifier {

  @Override
  public Classification classify(String input) {
    if (input.contains("Jane Doe")) {
      return Classification.label("identity");
    }
    if (input.contains("diabetes")) {
      return Classification.label("diagnosis");
    }
    return Classification.score(0.0);
  }
}
